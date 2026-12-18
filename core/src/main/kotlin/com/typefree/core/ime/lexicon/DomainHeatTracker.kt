package com.typefree.core.ime.lexicon

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

/**
 * Lightweight, privacy-safe session-level domain heat tracker inspired by multi-domain adaptive IMEs.
 *
 * Design principles:
 * - Zero cold-start pollution: all vertical domains start at heat `0`, contributing `0` boost.
 * - Organic multi-domain activation: selecting a vertical-domain word (sports, tech, entertainment,
 *   gaming, slang, or internet memes) increments that domain's heat (`+1`, capped at [MAX_HEAT])
 *   so same-pinyin / multi-key collisions naturally surface topic-relevant terms.
 * - Automatic decay: heat gently decays over unrelated commits and halves immediately when
 *   switching target apps (e.g. leaving Bilibili/game chat for work email).
 * - Strict incognito & privacy isolation: purely in-memory, never persisted, never tracks
 *   contacts or records updates when `isIncognito == true`.
 */
class DomainHeatTracker(
    domainWordTable: Map<String, Int> = DEFAULT_WORD_DOMAIN_MASKS
) {
    private val wordToMask: Map<String, Int> = domainWordTable
    private val heatBySlot = IntArray(DOMAIN_PACK_IDS.size)
    private val lastCommitTickBySlot = IntArray(DOMAIN_PACK_IDS.size)

    @Volatile
    private var commitTick: Int = 0

    @Volatile
    private var lastPackageName: String = ""

    /**
     * Records a committed word. Increments heat for matching vertical domain(s) and gently decays
     * stale domains that have not been touched recently.
     */
    @Synchronized
    fun recordCommittedWord(word: String, isIncognito: Boolean = false) {
        if (isIncognito) return
        val clean = word.trim()
        if (clean.length < 2) return

        commitTick++
        val mask = resolveDomainMask(clean)
        if (mask != 0) {
            for (slot in heatBySlot.indices) {
                if ((mask and (1 shl slot)) != 0) {
                    heatBySlot[slot] = (heatBySlot[slot] + 1).coerceAtMost(MAX_HEAT)
                    lastCommitTickBySlot[slot] = commitTick
                }
            }
        }

        // Gentle decay for untouched domains every DECAY_INTERVAL_COMMITS commits
        for (slot in heatBySlot.indices) {
            if (heatBySlot[slot] > 0 && (mask and (1 shl slot)) == 0) {
                if (commitTick - lastCommitTickBySlot[slot] >= DECAY_INTERVAL_COMMITS) {
                    heatBySlot[slot] = (heatBySlot[slot] - 1).coerceAtLeast(0)
                    lastCommitTickBySlot[slot] = commitTick
                }
            }
        }
    }

    /**
     * Halves all active domain heats when the user switches to a different target app so
     * entertainment/gaming heat does not linger in formal work/email apps.
     */
    @Synchronized
    fun onAppContextChanged(packageName: String) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return
        if (lastPackageName.isNotEmpty() && lastPackageName != cleanPkg) {
            for (slot in heatBySlot.indices) {
                heatBySlot[slot] = heatBySlot[slot] / 2
            }
        }
        lastPackageName = cleanPkg
    }

    /**
     * Clears all in-memory session domain heats (e.g. entering incognito mode).
     */
    @Synchronized
    fun reset() {
        for (slot in heatBySlot.indices) {
            heatBySlot[slot] = 0
            lastCommitTickBySlot[slot] = 0
        }
        commitTick = 0
    }

    /**
     * Returns the current heat `[0, MAX_HEAT]` for [packId].
     */
    @Synchronized
    fun currentHeat(packId: String): Int {
        val slot = DOMAIN_PACK_IDS.indexOf(packId)
        return if (slot in heatBySlot.indices) heatBySlot[slot] else 0
    }

    /**
     * Returns the bounded rerank score boost `[0, MAX_SCORE_BOOST]` for [candidateText].
     * Always `0` on cold start or for non-domain words.
     */
    @Synchronized
    fun scoreBoostFor(candidateText: String): Int {
        val mask = wordToMask[candidateText] ?: return 0
        var maxHeat = 0
        for (slot in heatBySlot.indices) {
            if ((mask and (1 shl slot)) != 0 && heatBySlot[slot] > maxHeat) {
                maxHeat = heatBySlot[slot]
            }
        }
        if (maxHeat <= 0) return 0
        return min(maxHeat * POINTS_PER_HEAT, MAX_SCORE_BOOST)
    }

    /**
     * Returns true if any vertical domain currently has non-zero heat.
     */
    @Synchronized
    fun hasAnyActiveHeat(): Boolean {
        for (h in heatBySlot) {
            if (h > 0) return true
        }
        return false
    }

    /**
     * Resolves domain bitmask for a committed word or assembled sentence:
     * - Fast O(1) exact lookup first for regular 2–4 char words.
     * - For longer assembled sentences (`len >= 4`), runs an O(L) sliding window (4→3→2 chars)
     *   to combine domain hits without double-heating any single domain within one commit.
     */
    private fun resolveDomainMask(clean: String): Int {
        val exact = wordToMask[clean]
        if (exact != null && exact != 0) return exact
        if (clean.length < 4) return 0
        val cappedLen = min(clean.length, MAX_SCAN_SENTENCE_LEN)
        var combinedMask = 0
        for (start in 0 until cappedLen) {
            val maxWindow = min(4, cappedLen - start)
            for (winLen in maxWindow downTo 2) {
                val sub = clean.substring(start, start + winLen)
                val subMask = wordToMask[sub]
                if (subMask != null && subMask != 0) {
                    combinedMask = combinedMask or subMask
                    break
                }
            }
        }
        return combinedMask
    }

    companion object {
        const val MAX_HEAT: Int = 4
        const val POINTS_PER_HEAT: Int = 10
        const val MAX_SCORE_BOOST: Int = 28
        const val DECAY_INTERVAL_COMMITS: Int = 10
        const val MAX_SCAN_SENTENCE_LEN: Int = 32

        val DOMAIN_PACK_IDS: List<String> = listOf(
            CuratedLexiconCatalog.PACK_ID_SPORTS,
            CuratedLexiconCatalog.PACK_ID_TECH_INTERNET,
            CuratedLexiconCatalog.PACK_ID_ENTERTAINMENT,
            CuratedLexiconCatalog.PACK_ID_GAMING,
            CuratedLexiconCatalog.PACK_ID_SLANG_TRENDS,
            CuratedLexiconCatalog.PACK_ID_INTERNET_MEMES
        )

        private val DEFAULT_WORD_DOMAIN_MASKS: Map<String, Int> by lazy {
            val map = ConcurrentHashMap<String, Int>(3072)
            DOMAIN_PACK_IDS.forEachIndexed { slot, packId ->
                val bit = 1 shl slot
                val pack = CuratedLexiconCatalog.findPack(packId) ?: return@forEachIndexed
                for (rawWord in pack.words) {
                    val w = rawWord.trim()
                    if (w.length >= 2) {
                        map.merge(w, bit) { prev, next -> prev or next }
                    }
                }
            }
            map
        }
    }
}

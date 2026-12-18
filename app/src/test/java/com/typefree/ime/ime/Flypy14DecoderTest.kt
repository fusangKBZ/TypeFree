package com.typefree.ime.ime

import com.typefree.ime.ime.engine.CandidateContextReranker.IndexedCandidate
import com.typefree.ime.ime.engine.Flypy14Decoder
import com.typefree.ime.ime.engine.Flypy14SlotCharIndex
import com.typefree.ime.ime.engine.Flypy14Words
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.RimeCandidate
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class Flypy14DecoderTest {
    companion object {
        private val root = listOf("src/main/assets", "app/src/main/assets").map(::File).first { it.exists() }
        internal val index by lazy {
            Flypy14SlotCharIndex().apply {
                File(root, "rime/cn_dicts/8105.dict.yaml").useLines { loadFromLines(it) }
                File(root, "rime/cn_dicts/base.dict.yaml").useLines { loadBaseAttestationFromLines(it) }
            }
        }
        private val words by lazy {
            File(root, "predict/flypy14_words.tsv").useLines { Flypy14Words.load(it) }
        }
        internal fun decoder() = File(root, "predict/flypy14_lm.tsv").useLines { Flypy14Decoder.load(it, words) }
    }

    @Test fun wordIndexEnforcesBothCharactersOfAnExactSwipe() {
        val code = "JBQUJl"
        assertTrue(words.endingAt(code, 3).any { it.text == "金曲奖" })
        assertTrue(words.endingAt("jbqujl", 3).any { it.text == "金曲奖" })
        assertFalse(words.endingAt("kBQUJl", 3).any { it.text == "金曲奖" })
        assertFalse(words.endingAt("JnQUJl", 3).any { it.text == "金曲奖" })
        assertTrue(words.endingAt("BUGC" + code, 5).any { it.text == "金曲奖" })
    }

    @Test fun partialMalformedAndSingleSyllablesDoNotPassThrough() {
        for (code in listOf("BU", "BU'", "BUG", "B'UGC", ";BUGC", "BU''GC", "BU".repeat(21))) {
            assertNull(code, index.resolveBeamInputsForRawCode(code, 2))
        }
        assertNull(index.resolveBeamInputsForRawCode("BUGC"))
        assertEquals(2, index.resolveBeamInputsForRawCode("BU'GC", 2)!!.slotCharLists.size)
        assertEquals("ni hao", index.readingForCandidate("BUGC", "你好"))
        assertNull(index.readingForCandidate("bUGC", "你好"))
    }

    @Test fun cachedPrefixAgreesWithColdSearchAfterEditsAndContextChanges() {
        val decoder = decoder()
        fun page(code: String, context: String): List<IndexedCandidate> {
            val lead = RimeCandidate("你", "ni")
            val input = index.resolveBeamInputsForRawCode(code, 2)!!
            return decoder.merge(code, input, context, listOf(IndexedCandidate(FlypyCandidate("你", ""), 0)), listOf(lead))
        }
        val cases = listOf("BUGC" to "", "BUGCmA" to "", "BUGC" to "", "BUZUGE" to "我",
            "BUZUGE" to "很", "nUZuGE" to "", "BUGC" to "")
        val incremental = cases.map { (code, context) -> page(code, context) }
        for ((i, pair) in cases.withIndex()) {
            decoder.reset()
            val cold = page(pair.first, pair.second)
            assertEquals(cold, incremental[i])
            assertEquals(cold.size, cold.distinctBy { it.candidate.text }.size)
        }
        assertTrue(incremental.first().any { it.candidate.text == "你好" })
    }

    @Test fun nativeHitKeepsIndexAndShortWordRespondsToContext() {
        val decoder = decoder()
        val code = "JJGO"
        val input = index.resolveBeamInputsForRawCode(code, 2)!!
        val meta = listOf("经过", "看过", "经国").map { RimeCandidate(it, "", false, true) }
        val native = meta.mapIndexed { n, item -> IndexedCandidate(FlypyCandidate(item.text, ""), n) }
        assertEquals(0, decoder.merge(code, input, "", native, meta).first().originalRimeIndex)
        val contextual = decoder.merge(code, input, "我", native, meta)
        assertEquals(1, contextual.first().originalRimeIndex)
        assertEquals(0, contextual[1].originalRimeIndex)
        assertEquals(1, contextual.count { it.candidate.text == "看过" })
        assertEquals(0, decoder.merge(code, input, "我。", native, meta).first().originalRimeIndex)
    }
}

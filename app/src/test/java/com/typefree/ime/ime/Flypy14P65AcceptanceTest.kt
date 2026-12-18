package com.typefree.ime.ime

import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.*
import com.typefree.rime.*
import org.junit.Assert.*
import org.junit.Test

class Flypy14P65AcceptanceTest {

    private val scheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
    private var raw = ""
    private val client = FakeRimeClient {
        RimeContextSnapshot(preedit=raw,rawInput=raw,candidates=listOf(
            RimeCandidate("你在打什么", "ni zai da shen me", isFullCoverage=true),
            RimeCandidate("你在发什么", "ni zai fa shen me", isFullCoverage=true)
        ))
    }
    private fun type(keys: String = "BUZDDAUDmE") =
        RimeInputEngine(client, scheme).apply {
            keys.forEach { raw += it; onKey(KeyInput.CharKey(it)) }
        }

    @Test fun twoReadingsAdvanceWithoutCommit() {
        val e = type()
        val opts = e.state.value.t9Syllables
        assertTrue(opts.toString(), "ni zai" in opts)
        e.pickFlypy14Reading("ni zai")
        val s = e.state.value
        assertEquals("ni'zd'DAUDmE",s.rawCode)
        assertEquals(listOf("ni","zai"),s.lockedSyllables)
        assertTrue(s.isComposing)
        assertEquals(-1,client.lastSelectedIndex)
        assertEquals("",s.activeSyllable)
        assertNull(e.syllableBrowse)
        assertTrue(s.t9Syllables.toString(),"da" in s.t9Syllables)
        assertFalse("ni zai" in s.t9Syllables)
    }

    @Test fun canAdvanceAgainAndUndoLastFilter() {
        val e = type()
        e.pickFlypy14Reading("ni zai")
        e.pickFlypy14Reading("da")
        assertEquals("ni'zd'da'UDmE",e.state.value.rawCode)
        assertTrue(e.state.value.t9Syllables.toString(),"shen" in e.state.value.t9Syllables)
        e.pickFlypy14Reading("shen")
        assertTrue("me" in e.state.value.t9Syllables)
        e.pickFlypy14Reading("me")
        assertEquals("me",e.state.value.activeSyllable)
        e.browseSyllable("")
        assertEquals("ni'zd'da'uf'mE",e.state.value.rawCode)
        assertEquals(listOf("ni","zai","da","shen"),e.state.value.lockedSyllables)
    }

    @Test fun switchingFinalReadingRemainsReversible() {
        val e = type("BU")
        e.pickFlypy14Reading("ni")
        assertEquals("ni",e.state.value.activeSyllable)
        e.pickFlypy14Reading("bu")
        assertEquals("bu",e.state.value.activeSyllable)
        e.browseSyllable("")
        assertEquals("BU",e.state.value.rawCode)
    }

    @Test fun staleOptionDoesNotAdvanceAndUnlockRestoresKeys() {
        val e = type()
        e.pickFlypy14Reading("ni zai")
        val after = e.state.value
        e.pickFlypy14Reading("ni zai")
        assertEquals(after,e.state.value)

        e.unlockFlypy14SyllableAt(0)
        assertEquals("BUZDDAUDmE",e.state.value.rawCode.replace("'",""))
        assertTrue(e.state.value.lockedSyllables.isEmpty())
    }

    @Test fun explicitTapCanConfirmAnAlreadyPreviewedPrefix() {
        val e = type()
        e.browseSyllable("ni zai")
        assertEquals("ni zai", e.syllableBrowse?.selected)
        val reads = client.reads.size
        e.pickFlypy14Reading("ni zai")
        assertNull(e.syllableBrowse)
        assertEquals(reads, client.reads.size)
        assertTrue("da" in e.state.value.t9Syllables)
    }

    @Test fun oneRemainingKeyIsNotDiscarded() {
        val e = type("BUD")
        e.pickFlypy14Reading("ni")
        assertEquals("ni'D", e.state.value.rawCode)
        assertNull(e.syllableBrowse)
        assertEquals(listOf("ni"), e.state.value.lockedSyllables)
        assertEquals(-1, client.lastSelectedIndex)
    }

    @Test fun exactSuffixSurvivesPrefixChoice() {
        val e = type("BUZDdaufme")
        e.pickFlypy14Reading("ni zai")
        assertEquals("ni'zd'daufme", e.state.value.rawCode)
        assertEquals(listOf("ni","zai"), e.state.value.lockedSyllables)
        assertNull(e.syllableBrowse)
        assertEquals(-1, client.lastSelectedIndex)
    }

    @Test fun mixedTapAndExactInputRetainsTailChoices() {
        val e = type("nUzDDAUDmE")
        e.pickFlypy14Reading("ni zai")
        assertEquals("ni'zd'DAUDmE", e.state.value.rawCode)
        assertTrue("da" in e.state.value.t9Syllables)
        assertTrue("fa" in e.state.value.t9Syllables)
    }

    @Test fun multiSyllableLock_prunesLowFreqCombos_andSurfacesAlgorithmRankedSingleChars() {
        val base = listOf(
            RimeCandidate("不知", "bu zhi", isSentence = false, isFullCoverage = true),
            RimeCandidate("布置", "bu zhi", isSentence = false, isFullCoverage = true),
            RimeCandidate("不止", "bu zhi", isSentence = false, isFullCoverage = true),
            RimeCandidate("布织", "bu zhi", isSentence = true, isFullCoverage = true),
            RimeCandidate("步纸", "bu zhi", isSentence = true, isFullCoverage = true),
            RimeCandidate("部直", "bu zhi", isSentence = true, isFullCoverage = true),
            RimeCandidate("不值", "bu zhi", isSentence = false, isFullCoverage = true),
            RimeCandidate("不致", "bu zhi", isSentence = false, isFullCoverage = true),
            RimeCandidate("补职", "bu zhi", isSentence = false, isFullCoverage = true),
            RimeCandidate("捕治", "bu zhi", isSentence = false, isFullCoverage = true),
            RimeCandidate("不", "bu", isSentence = false, isFullCoverage = false),
            RimeCandidate("部", "bu", isSentence = false, isFullCoverage = false),
            RimeCandidate("步", "bu", isSentence = false, isFullCoverage = false),
            RimeCandidate("布", "bu", isSentence = false, isFullCoverage = false)
        )
        val cands = base.map { com.typefree.ime.ime.flypy.FlypyCandidate(it.text) }
        val idxMap = IntArray(base.size) { it }
        val shaped = Flypy14ReadingPolicy.shapeMultiSyllableLockedCandidates(
            candidates = cands,
            rimeIndexMap = idxMap,
            rimeMeta = base,
            lockedSyllables = listOf("bu", "zhi"),
            fallbackSingleChars = listOf("不", "部", "步", "布", "补"),
            singleCharScoreProvider = { ch -> if (ch == "步") 12.0 else 0.0 }
        )
        val texts = shaped.candidates.map { it.text }
        // Front has at most 5 high-frequency dictionary words; stitched isSentence noise dropped
        assertFalse("布织" in texts)
        assertFalse("步纸" in texts)
        assertFalse("捕治" in texts)
        assertEquals(listOf("不知", "布置", "不止", "不值", "不致"), texts.take(5))
        // Immediately followed by algorithm-ranked single chars ("步" boosted by context) + fallback "补"
        assertEquals("步", texts[5])
        assertTrue(listOf("不", "部", "布", "补").all { it in texts.drop(5) })
        // Native Rime index preserved for Rime-backed single chars, -1 for fallback
        assertEquals(12, shaped.rimeIndexMap[5])
        assertEquals(-1, shaped.rimeIndexMap[texts.indexOf("补")])
    }

    @Test fun multiSyllableLock_partialCommitsFallbackSingleChar_andKeepsRemainingLockedSyllable() {
        var curCode = ""
        val customClient = FakeRimeClient {
            when (curCode) {
                "ni'zd" -> RimeContextSnapshot(
                    preedit = curCode, rawInput = curCode,
                    candidates = listOf(
                        RimeCandidate("你在", "ni zai", isFullCoverage = true),
                        RimeCandidate("尼载", "ni zai", isSentence = true, isFullCoverage = true)
                    )
                )
                "zd" -> RimeContextSnapshot(
                    preedit = curCode, rawInput = curCode,
                    candidates = listOf(
                        RimeCandidate("在", "zai", isFullCoverage = true),
                        RimeCandidate("再", "zai", isFullCoverage = true)
                    )
                )
                else -> RimeContextSnapshot(
                    preedit = curCode, rawInput = curCode,
                    candidates = listOf(RimeCandidate("你在", "ni zai", isFullCoverage = true))
                )
            }
        }
        val slotIndex = Flypy14SlotCharIndex().apply {
            loadFromLines(sequenceOf("---", "...", "你\tni\t500000", "尼\tni\t20000", "在\tzai\t600000"))
        }
        val e = RimeInputEngine(customClient, scheme, flypy14SlotCharIndex = slotIndex)
        for (ch in "BUZD") { curCode += ch; e.onKey(KeyInput.CharKey(ch)) }
        curCode = "ni'zd"
        e.pickFlypy14Reading("ni zai")
        val afterLock = e.state.value.candidates.map { it.text }
        assertEquals(listOf("你在", "你", "尼"), afterLock)
        // Selecting fallback single char "你" partially commits "你" and keeps remaining locked "zai" ("zd")
        curCode = "zd"
        val res = e.select(1)
        assertEquals(EngineResult.Consumed, res)
        assertEquals("zd", e.state.value.rawCode)
        assertEquals(listOf("zai"), e.state.value.lockedSyllables)
        assertTrue(e.state.value.preedit.startsWith("你"))
        val finalCommit = e.select(1)
        assertEquals(EngineResult.Commit("你再", remainComposing = false), finalCommit)
    }

    private inner class FakeRimeClient(
        private var snapshotProvider: () -> RimeContextSnapshot = { RimeContextSnapshot() }
    ) : RimeSessionClient {
        var lastSelectedIndex: Int = -1
        override var activeSchemaId: String = "double_pinyin_flypy_14"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = false
        override var isDeployed: Boolean = true
        override var wordCount: Int = 45_000
        override fun initialize(sharedDir: String, userDir: String): Boolean = true
        override fun deploy(schemaId: String): Boolean = true
        override fun selectSchema(schemaId: String): Boolean {
            activeSchemaId = schemaId
            return true
        }
        override fun processKey(keyCode: Int, mask: Int): Boolean = true
        override fun processKeyText(keys: String): RimeContextSnapshot { raw = keys; return snapshotProvider() }
        val reads=mutableListOf<Int>()
        override fun getContext(maxCandidates: Int): RimeContextSnapshot {
            reads.add(maxCandidates)
            val snapshot = snapshotProvider()
            return snapshot.copy(candidates=snapshot.candidates.take(maxCandidates), hasMore=snapshot.candidates.size>maxCandidates)
        }
        override fun selectCandidate(index: Int): String? {
            lastSelectedIndex = index
            return snapshotProvider().candidates.getOrNull(index)?.text
        }
        override fun commitComposition(): String? = null
        override fun getCommit(): String? = null
        override fun clearComposition() {}
        override fun setOption(option: String, value: Boolean) {}
        override fun getOption(option: String): Boolean = false
        override fun syncUserData(): Boolean = true
        override fun getVersion(): String = "1.17.0-fake"
    }
}

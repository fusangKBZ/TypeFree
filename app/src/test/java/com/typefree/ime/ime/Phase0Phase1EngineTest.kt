package com.typefree.ime.ime

import android.view.inputmethod.InputConnection
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.HistoryRetention
import com.typefree.ime.data.InMemoryKeyValueStore
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.JvmAesGcmCipher
import com.typefree.ime.data.SecretVault
import com.typefree.ime.data.SnippetEntry
import com.typefree.ime.ime.candidates.StripTouchSnapshotGuard
import com.typefree.ime.ime.engine.CandidateContextReranker
import com.typefree.ime.ime.engine.EngineResult
import com.typefree.ime.ime.engine.Flypy14AdaptiveScheduler
import com.typefree.ime.ime.engine.Flypy14CandidateFusion
import com.typefree.ime.ime.engine.Flypy14PairwiseRanker
import com.typefree.ime.ime.engine.Flypy14ScheduledTask
import com.typefree.ime.ime.engine.Flypy14SeededExactScoreCache
import com.typefree.ime.ime.engine.Flypy14SlotCharIndex
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.engine.NeuralBeamDecoder
import com.typefree.ime.ime.engine.NeuralSentenceScorer
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.engine.SelectionHistory
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.ime.ime.predict.EnglishWordSuggester
import com.typefree.ime.ime.predict.PredictionCoordinator
import com.typefree.ime.ime.predict.PredictionStore
import com.typefree.ime.network.AiPipelineEngine
import com.typefree.rime.NeuralBeamCandidate
import com.typefree.rime.RimeBridge
import com.typefree.rime.RimeCandidate
import com.typefree.rime.RimeContextSnapshot
import com.typefree.rime.RimeSessionClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Unit regression suite for Milestone 1:
 * - Phase 0 deterministic Kotlin engine / privacy / UX bug fixes
 * - Phase 1 16ms single-frame silent fusion + strict WYSIWYG Space contract (ADR-009)
 */
class Phase0Phase1EngineTest {

    private class ScriptedRimeClient(
        private val acceptProcessKey: () -> Boolean = { true },
        private val snapshotForRaw: (String) -> RimeContextSnapshot
    ) : RimeSessionClient {
        val rawBuffer = StringBuilder()
        var lastSelectedIndex: Int = -1
        override var activeSchemaId: String = "rime_ice"
        override var pageSize: Int = 24
        override val isNativeLoaded: Boolean = true
        override var isDeployed: Boolean = true
        override val wordCount: Int = 50_000
        override fun initialize(sharedDir: String, userDir: String): Boolean = true
        override fun deploy(schemaId: String): Boolean = true
        override fun selectSchema(schemaId: String): Boolean {
            activeSchemaId = schemaId
            return true
        }
        override fun processKey(keyCode: Int, mask: Int): Boolean {
            if (!acceptProcessKey()) return false
            if (keyCode == RimeBridge.XK_BackSpace) {
                if (rawBuffer.isNotEmpty()) rawBuffer.deleteCharAt(rawBuffer.length - 1)
                return true
            }
            rawBuffer.append(keyCode.toChar())
            return true
        }
        override fun processKeyText(keys: String): RimeContextSnapshot {
            rawBuffer.clear()
            rawBuffer.append(keys)
            return getContext(pageSize)
        }
        override fun getContext(maxCandidates: Int): RimeContextSnapshot {
            val raw = rawBuffer.toString()
            if (raw.isEmpty()) return RimeContextSnapshot()
            val snap = snapshotForRaw(raw)
            return snap.copy(
                rawInput = snap.rawInput.ifEmpty { raw },
                preedit = snap.preedit.ifEmpty { raw },
                candidates = snap.candidates.take(maxCandidates)
            )
        }
        override fun selectCandidate(index: Int): String? {
            lastSelectedIndex = index
            val text = snapshotForRaw(rawBuffer.toString()).candidates.getOrNull(index)?.text
            rawBuffer.clear()
            return text
        }
        override fun commitComposition(): String? {
            val text = snapshotForRaw(rawBuffer.toString()).candidates.firstOrNull()?.text
            rawBuffer.clear()
            return text
        }
        override fun getCommit(): String? = null
        override fun clearComposition() {
            rawBuffer.clear()
        }
        override fun setOption(option: String, value: Boolean) {}
        override fun getOption(option: String): Boolean = false
        override fun syncUserData(): Boolean = true
        override fun getVersion(): String = "1.17.0-test"
    }

    private fun testHost(
        scope: CoroutineScope,
        state: MutableStateFlow<ImeUiState>,
        committed: MutableList<String> = mutableListOf()
    ): ImeHostCallbacks {
        val repo = AppRepository(
            appContext = null,
            publicStore = InMemoryKeyValueStore(),
            secretVault = SecretVault(store = InMemoryKeyValueStore(), cipher = JvmAesGcmCipher())
        )
        return object : ImeHostCallbacks {
            override val scope: CoroutineScope = scope
            override val repository: AppRepository = repo
            override val aiEngine: AiPipelineEngine = AiPipelineEngine()
            override val stateFlow: MutableStateFlow<ImeUiState> = state
            override fun currentInputConnection(): InputConnection? = null
            override fun performKeyFeedback(strong: Boolean) {}
            override fun performHaptic(strong: Boolean) {}
            override fun showQuickActionToast(message: String) {}
            override fun commitDirectText(
                text: String,
                recordUndo: Boolean,
                markManualEdit: Boolean,
                playFeedback: Boolean
            ) {
                committed.add(text)
            }
            override fun pushUndoSnapshot(snapshot: UndoSnapshot?) {}
            override fun peekTopUndoSnapshot(): UndoSnapshot? = null
            override fun recordManualEditTouch() {}
            override fun tryAutoLearnFromRecentEdit() {}
            override fun onDictationCommittedForAutoLearn(fullBufferAfterCommit: String) {}
            override fun clearAutoLearnBaseline() {}
            override fun readSelectedTextSafely(): String = ""
            override fun readSurroundingBeforeCursor(maxChars: Int): String = ""
            override fun readFullEditorTextSafely(): String = ""
            override fun readSystemClipboardText(): String = ""
            override fun syncSystemClipboardIfNeeded(allowFreshBanner: Boolean) {}
            override fun archiveWavForHistory(wavFile: File, retention: HistoryRetention): File = wavFile
            override fun getLastRecordingWavFile(): File = File("dummy.wav")
            override fun hasRetryWavFile(): Boolean = false
        }
    }

    @Test
    fun zeroContextSingleChar_preservesNativeRimeOrder_andGuardsEmptyReadingPolyphone() {
        val reranker = CandidateContextReranker()
        val cands = listOf(
            FlypyCandidate("是", ""),
            FlypyCandidate("时", ""),
            FlypyCandidate("事", ""),
            FlypyCandidate("十", "")
        )
        val metaEmptyReading = cands.map { RimeCandidate(it.text, comment = "", isFullCoverage = true) }

        // Zero context + zero domain heat MUST never scramble native single-char Rime order.
        val zeroCtxOut = reranker.rerank(
            rimeCandidates = cands,
            prevPrevWord = null,
            prevWord = null,
            isFixedCandidateOrder = false,
            contextScorer = null,
            rimeCandidateMeta = metaEmptyReading
        )
        assertEquals(listOf("是", "时", "事", "十"), zeroCtxOut.map { it.candidate.text })
        assertEquals(listOf(0, 1, 2, 3), zeroCtxOut.map { it.originalRimeIndex })

        // Even with context present, empty reading on 26-key polyphones must not scramble when no
        // contextual or domain heat evidence exists for any single-char candidate.
        val noSignalOut = reranker.rerank(
            rimeCandidates = cands,
            prevPrevWord = null,
            prevWord = "今天",
            isFixedCandidateOrder = false,
            contextScorer = null,
            rimeCandidateMeta = metaEmptyReading
        )
        assertEquals(listOf("是", "时", "事", "十"), noSignalOut.map { it.candidate.text })
    }

    @Test
    fun prunedCharPrior_returnsSmoothPenaltyNotZero_inRerankerAndFusion() {
        val reranker = CandidateContextReranker()
        val slots = listOf("你不好", "住知", "的得")
        val priors = listOf(
            floatArrayOf(-0.2f, -0.3f, -0.4f),
            floatArrayOf(-0.25f, -0.35f),
            floatArrayOf(-0.1f, -0.5f)
        )

        val inSlotPrior = reranker.computeMeanSlotPrior("你住的", slots, priors)
        val prunedPrior = reranker.computeMeanSlotPrior("泥住的", slots, priors)
        assertTrue(
            "Pruned char '泥' must receive smooth penalty strictly lower than in-slot '你' ($prunedPrior vs $inSlotPrior)",
            prunedPrior < inSlotPrior - 0.5f
        )

        // Even when beamSlotPriors is null, missing char in a non-empty slot must still get -2.8f penalty (not 0.0f).
        val noPriorInSlot = reranker.computeMeanSlotPrior("你住的", slots, null)
        val noPriorPruned = reranker.computeMeanSlotPrior("泥住的", slots, null)
        assertEquals(0.0f, noPriorInSlot, 1e-4f)
        assertTrue(
            "Expected pruned char mean prior near -2.8/3 (~ -0.933f), got $noPriorPruned",
            noPriorPruned < -0.8f
        )

        // Verify Flypy14CandidateFusion does not let an un-slotted character beat an in-slot candidate
        // with slightly lower neural score due to prior inversion.
        val nativeRanked = listOf(
            CandidateContextReranker.IndexedCandidate(FlypyCandidate("泥住的", ""), 0),
            CandidateContextReranker.IndexedCandidate(FlypyCandidate("你住的", ""), 1)
        )
        val rimeMeta = listOf(
            RimeCandidate("泥住的", "ni zhu de", isSentence = true, isFullCoverage = true),
            RimeCandidate("你住的", "ni zhu de", isSentence = true, isFullCoverage = true)
        )
        val exactScorer = object : NeuralSentenceScorer {
            override fun scoreSentences(precedingContext: String, sentences: List<String>): FloatArray =
                scoreSentencesExact(precedingContext, sentences)

            override fun scoreSentencesExact(precedingContext: String, sentences: List<String>): FloatArray =
                FloatArray(sentences.size) { i ->
                    // Raw LM slightly prefers "泥住的" by 0.15, but "泥" is pruned from slot 0 (-2.8/3 = -0.933 penalty).
                    if (sentences[i] == "泥住的") -3.00f else -3.15f
                }
        }
        val merged = Flypy14CandidateFusion.merge(
            nativeRanked = nativeRanked,
            localRanked = nativeRanked.toList(),
            neuralRanked = nativeRanked.toList(),
            rimeCandidateMeta = rimeMeta,
            expectedSyllableCount = 3,
            hasLocalDecoder = true,
            precedingContext = "",
            neuralScorer = exactScorer,
            beamSlotCharLists = slots,
            beamSlotPriors = priors,
            contextReranker = reranker
        )
        assertEquals("你住的", merged.first().candidate.text)

        // Also verify with beamSlotPriors = null (pruned char still gets -2.8f penalty, not 0.0f inversion)
        val mergedNoPriors = Flypy14CandidateFusion.merge(
            nativeRanked = nativeRanked,
            localRanked = nativeRanked.toList(),
            neuralRanked = nativeRanked.toList(),
            rimeCandidateMeta = rimeMeta,
            expectedSyllableCount = 3,
            hasLocalDecoder = true,
            precedingContext = "",
            neuralScorer = exactScorer,
            beamSlotCharLists = slots,
            beamSlotPriors = null,
            contextReranker = reranker
        )
        assertEquals("你住的", mergedNoPriors.first().candidate.text)
    }

    @Test
    fun seededExactLogZCache_eliminatesRedundantRescoringOfBeamWinners() {
        val index = Flypy14SlotCharIndex()
        index.loadFromLines(
            sequenceOf(
                "---", "name: test", "...",
                "你\tni\t1422192", "不\tbu\t2985809",
                "住\tzhu\t2114870", "知\tzhi\t4397165",
                "的\tde\t76938354", "得\tde\t7186260",
                "也\tye\t9508702", "太\ttai\t1962845",
                "远\tyuan\t1319096", "了\tle\t3481243"
            )
        )
        val exactScoredSentences = mutableListOf<String>()
        val countingScorer = object : NeuralSentenceScorer {
            override fun scoreSentences(precedingContext: String, sentences: List<String>): FloatArray =
                FloatArray(sentences.size) { -4.2f }

            override fun scoreSentencesExact(precedingContext: String, sentences: List<String>): FloatArray {
                exactScoredSentences.addAll(sentences)
                return FloatArray(sentences.size) { i ->
                    if (sentences[i] == "不住的也太远") -4.4f else -4.6f
                }
            }
        }

        // Direct unit check on Flypy14SeededExactScoreCache
        val cache = Flypy14SeededExactScoreCache(countingScorer)
        cache.seedExactScore("今天", "你住的也太远", -3.1f)
        val cachedOut = cache.scoreSentencesExact("今天", listOf("你住的也太远", "不住的也太远"))
        assertEquals(-3.1f, cachedOut[0], 1e-4f)
        assertEquals(-4.4f, cachedOut[1], 1e-4f)
        assertEquals(listOf("不住的也太远"), exactScoredSentences)

        // End-to-end RimeInputEngine sync check: beam winner must NOT be rescored by scoreSentencesExact
        exactScoredSentences.clear()
        val client = ScriptedRimeClient { raw ->
            RimeContextSnapshot(
                preedit = raw,
                rawInput = raw,
                candidates = listOf(
                    RimeCandidate("不住的也太远", "bu zhu de ye tai yuan", isSentence = true, isFullCoverage = true),
                    RimeCandidate("不知的也太远", "bu zhi de ye tai yuan", isSentence = true, isFullCoverage = true)
                )
            )
        }
        val engine = RimeInputEngine(
            rimeBridge = client,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralSentenceScorer = countingScorer,
            neuralBeamDecoder = NeuralBeamDecoder { _, slots ->
                if (slots.size == 6) listOf(NeuralBeamCandidate("你住的也太远", -3.2f)) else emptyList()
            },
            flypy14SlotCharIndex = index
        )
        for (ch in "BUCUDETETDTE") {
            engine.onKey(KeyInput.CharKey(ch))
        }
        assertEquals("你住的也太远", engine.state.value.candidates.first().text)
        assertFalse(
            "Beam winner must reuse seeded exact-logZ score without redundant Transformer pass",
            "你住的也太远" in exactScoredSentences
        )
    }

    @Test
    fun pairwiseThreeTierBackoff_ctx2_ctx1_global_andSpecificOverridesGlobal() {
        var now = 1_900_000_000_000L
        val history = SelectionHistory(clock = { now })
        val key = "${InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14.name}:BU"
        val rimeMeta = listOf(
            RimeCandidate("不", "bu", isFullCoverage = true),
            RimeCandidate("步", "bu", isFullCoverage = true),
            RimeCandidate("布", "bu", isFullCoverage = true),
            RimeCandidate("部", "bu", isFullCoverage = true)
        )
        val cands = rimeMeta.map { FlypyCandidate(it.text, "") }
        val ids = IntArray(cands.size) { it }

        // Digest tiers skip trailing punctuation/spaces cleanly
        assertEquals(
            SelectionHistory.pairwiseContext2Digest("明天到达时"),
            SelectionHistory.pairwiseContext2Digest("明天到达时，  ")
        )
        assertEquals(
            SelectionHistory.pairwiseContext1Digest("明天通知时"),
            SelectionHistory.pairwiseContext1Digest("当你到达时。")
        )

        // Learn global preference for "部" over "不" (5 explicit picks, no context)
        repeat(5) {
            history.recordPairwise(key, "部", listOf("不", "步", "布"), displayedRank = 3, explicitBehindPick = true, context = null)
            now += 100
        }
        // Novel context ("今天下雨了，") falls back to Tier-3 global preference instead of returning null!
        val novelRanked = Flypy14PairwiseRanker.rerankCandidates(
            cands, ids, history, key, "今天下雨了，", "BU", 1, rimeMeta
        ).first.map { it.text }
        assertEquals("部", novelRanked.first())

        // Learn specific Tier-1 context ("去公园散") preferring "步" over "不" and "部"
        repeat(3) {
            history.recordPairwise(key, "步", listOf("不", "部", "布"), displayedRank = 1, explicitBehindPick = true, context = "去公园散")
            now += 100
        }
        val specificRanked = Flypy14PairwiseRanker.rerankCandidates(
            cands, ids, history, key, "周末去公园散", "BU", 1, rimeMeta
        ).first.map { it.text }
        assertEquals("步", specificRanked.first())

        // Unrelated novel context still falls back to global "部"
        val unrelatedRanked = Flypy14PairwiseRanker.rerankCandidates(
            cands, ids, history, key, "我们开会讨论", "BU", 1, rimeMeta
        ).first.map { it.text }
        assertEquals("部", unrelatedRanked.first())
    }

    @Test
    fun incognitoAndPersonalizationGuards_blockT9AndStandardNeural_andValidateContextDefaultsFalse() {
        val neuralCalls = AtomicInteger(0)
        val scorer = NeuralSentenceScorer { _, sents ->
            neuralCalls.incrementAndGet()
            FloatArray(sents.size) { -2.0f }
        }
        val snap = RimeContextSnapshot(
            preedit = "ni hao",
            candidates = listOf(
                RimeCandidate("去医院检查", "qu yi yuan jian cha", isSentence = true, isFullCoverage = true),
                RimeCandidate("去一院见察", "qu yi yuan jian cha", isSentence = true, isFullCoverage = true)
            )
        )

        for (scheme in listOf(InputScheme.RIME_PINYIN, InputScheme.RIME_T9_PINYIN)) {
            neuralCalls.set(0)
            val engine = RimeInputEngine(
                rimeBridge = ScriptedRimeClient { snap },
                initialScheme = scheme,
                neuralSentenceScorer = scorer
            )
            assertFalse("validateContextOnWorker must default to false", engine.validateContextOnWorker)

            val testChar = if (scheme == InputScheme.RIME_T9_PINYIN) '6' else 'q'
            engine.onKey(KeyInput.CharKey(testChar))
            assertEquals("Expected neural call in normal mode for $scheme", 1, neuralCalls.get())

            // Incognito must block neural completely
            neuralCalls.set(0)
            engine.clear()
            engine.setIncognitoMode(true)
            engine.onKey(KeyInput.CharKey(testChar))
            assertEquals("Incognito must block neural for $scheme", 0, neuralCalls.get())

            // allowPersonalization = false must block neural completely
            neuralCalls.set(0)
            engine.clear()
            engine.setIncognitoMode(false)
            engine.allowPersonalization = { false }
            engine.onKey(KeyInput.CharKey(testChar))
            assertEquals("allowPersonalization=false must block neural for $scheme", 0, neuralCalls.get())
        }
    }

    @Test
    fun processKeyFalseWithoutAdvance_doesNotDesyncCurrentRawCode_acrossAllSchemes() {
        for (scheme in listOf(
            InputScheme.RIME_PINYIN,
            InputScheme.RIME_T9_PINYIN,
            InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
        )) {
            var lockFree = true
            val client = ScriptedRimeClient(acceptProcessKey = { lockFree }) { raw ->
                RimeContextSnapshot(
                    preedit = raw,
                    rawInput = raw,
                    candidates = listOf(RimeCandidate("好", "hao", isFullCoverage = true))
                )
            }
            val engine = RimeInputEngine(rimeBridge = client, initialScheme = scheme)
            val firstCh = when (scheme) {
                InputScheme.RIME_T9_PINYIN -> '6'
                InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 -> 'B'
                else -> 'n'
            }
            val secondCh = when (scheme) {
                InputScheme.RIME_T9_PINYIN -> '4'
                InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 -> 'U'
                else -> 'i'
            }

            engine.onKey(KeyInput.CharKey(firstCh))
            assertEquals(firstCh.toString(), engine.state.value.rawCode)

            // Simulate lock contention: processKey returns false without advancing Rime state
            lockFree = false
            engine.onKey(KeyInput.CharKey(secondCh))
            assertEquals(
                "Rejected key under lock contention must not desync rawCode for $scheme",
                firstCh.toString(),
                engine.state.value.rawCode
            )
            assertEquals(firstCh.toString(), client.rawBuffer.toString())

            // Lock released: subsequent key advances both cleanly
            lockFree = true
            engine.onKey(KeyInput.CharKey(secondCh))
            assertEquals("$firstCh$secondCh", engine.state.value.rawCode)
        }
    }

    @Test
    fun snippetsRestored_inFlypy14AndStandard_preservingTwoKeyQuickSymbolsAndIndexMap() {
        val snippets = listOf(
            SnippetEntry(
                id = "addr",
                title = "地址",
                voiceTriggers = "",
                flypyCode = ";sd",
                content = "上海市张江88号",
                enabled = true
            )
        )

        // 1. Flypy14 mode: both ambiguous 14-key `;AD` and exact lowercase `;sd` return custom snippet
        val f14 = RimeInputEngine(
            rimeBridge = ScriptedRimeClient { RimeContextSnapshot() },
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
        )
        f14.updateSnippets(snippets)
        for (ch in ";AD") {
            f14.onKey(KeyInput.CharKey(ch))
        }
        assertTrue(
            "14-key ;AD must surface custom snippet",
            f14.state.value.candidates.any { it.text == "上海市张江88号" }
        )
        f14.clear()
        for (ch in ";sd") {
            f14.onKey(KeyInput.CharKey(ch))
        }
        assertTrue(
            "14-key lowercase ;sd must surface custom snippet",
            f14.state.value.candidates.any { it.text == "上海市张江88号" }
        )

        // 2. Standard 26-key mode: `;q` and `;s` stay pure 2-key quick symbols with zero snippet interference
        val std = RimeInputEngine(
            rimeBridge = ScriptedRimeClient { raw ->
                RimeContextSnapshot(
                    preedit = raw,
                    rawInput = raw,
                    candidates = listOf(
                        RimeCandidate("候0", "hou", isFullCoverage = true),
                        RimeCandidate("候1", "hou", isFullCoverage = true)
                    )
                )
            },
            initialScheme = InputScheme.RIME_PINYIN
        )
        std.updateSnippets(snippets)
        assertEquals(EngineResult.Consumed, std.onKey(KeyInput.CharKey(';')))
        assertEquals(EngineResult.Commit("……", remainComposing = false), std.onKey(KeyInput.CharKey('s')))
        assertEquals(EngineResult.Consumed, std.onKey(KeyInput.CharKey(';')))
        assertEquals(EngineResult.Commit("：“", remainComposing = false), std.onKey(KeyInput.CharKey('q')))
    }

    @Test
    fun neuralExecutorsSplit_typingNNAndPredictNN_isolatedThreads() {
        val typingDispatcher = RimeInputEngine.createDefaultNeuralAsyncDispatcher()
        val engine = RimeInputEngine(
            rimeBridge = ScriptedRimeClient { RimeContextSnapshot() },
            neuralAsyncDispatcher = typingDispatcher
        )
        val predictDispatcher = engine.effectivePredictNeuralDispatcher()
        assertNotNull(predictDispatcher)

        val typingThread = AtomicReference<String>("")
        val predictThread = AtomicReference<String>("")
        val latch = CountDownLatch(2)

        typingDispatcher.invoke(Runnable {
            typingThread.set(Thread.currentThread().name)
            latch.countDown()
        })
        predictDispatcher!!.invoke(Runnable {
            predictThread.set(Thread.currentThread().name)
            latch.countDown()
        })

        assertTrue(latch.await(3, TimeUnit.SECONDS))
        assertEquals(RimeInputEngine.TYPING_NEURAL_THREAD_NAME, typingThread.get())
        assertEquals(RimeInputEngine.PREDICT_NEURAL_THREAD_NAME, predictThread.get())
        assertFalse(typingThread.get() == predictThread.get())
    }

    @Test
    fun englishWordSuggester_ranksByRealZipfFrequencyInsteadOfLengthAlphabetical() {
        val suggester = EnglishWordSuggester()

        val th = suggester.suggestWords("th", limit = 6)
        assertTrue(th.isNotEmpty())
        assertEquals("the", th[0])

        val an = suggester.suggestWords("an", limit = 6)
        assertTrue(an.isNotEmpty())
        assertEquals("and", an[0])

        val wi = suggester.suggestWords("wi", limit = 6)
        assertTrue(
            "Top suggestions for 'wi' should prioritize high-frequency with/will over shorter rare words, got $wi",
            wi.take(2).containsAll(listOf("with", "will"))
        )

        // Exact casing conventions preserved
        val title = suggester.suggestWords("Th", limit = 4)
        assertEquals("The", title.first())
        val upper = suggester.suggestWords("GIT", limit = 4)
        assertTrue("GITHUB" in upper)
    }

    @Test
    fun undoRevertedCommittedText_feedsNegativeFeedbackToSelectionHistoryAndPredictionCoordinator() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val now = 1_900_000_000_000L
            val history = SelectionHistory(clock = { now })
            val store = PredictionStore.inMemory()
            val state = MutableStateFlow(
                ImeUiState(
                    tabMode = KeyboardTabMode.QWERTY,
                    isFlypyChineseMode = true,
                    activeInputScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
                )
            )
            val client = ScriptedRimeClient { raw ->
                RimeContextSnapshot(
                    preedit = raw,
                    rawInput = raw,
                    candidates = listOf(
                        RimeCandidate("家办", "jia ban", isFullCoverage = true),
                        RimeCandidate("加班", "jia ban", isFullCoverage = true)
                    )
                )
            }
            val engine = RimeInputEngine(
                rimeBridge = client,
                initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
            ).apply {
                selectionHistory = history
            }
            val controller = TypingController(
                host = testHost(scope, state),
                defaultRimeEngine = engine,
                predictionStore = store,
                settingsOverride = {
                    AppSettings(
                        inputScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
                        predictionEnabled = true
                    )
                }
            ).apply {
                rimeInputEngine = engine
            }

            // 1. Seed learned bigram "今天" -> "加班" via PredictionCoordinator
            controller.predictionCoordinator.onWordCommitted("今天", isComposing = false)
            controller.predictionCoordinator.onWordCommitted("加班", isComposing = false)
            assertTrue(store.queryNextWords("今天", limit = 5).contains("加班"))

            // 2. Record Flypy14 selection of "加班" in SelectionHistory under context "今天"
            val key = "${InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14.name}:JABD"
            history.recordFlypy14Selection(
                key = key,
                word = "加班",
                rank = 1,
                context = "今天",
                recordPick = true,
                losers = listOf("家办"),
                displayedRank = 1,
                explicitBehindPick = true
            )

            // 3. Single swipe-up backspace undo reverting "加班" feeds negative feedback into BOTH stores
            controller.onUndoRevertedCommittedText("加班", deletedChars = 2)
            assertTrue(
                "SelectionHistory must suppress undone Flypy14 choice",
                history.pairwiseBackoffBuckets(key, "今天").ctx2?.suppressions?.containsKey("加班") == true
            )
            assertFalse(
                "PredictionStore must roll back undone bigram transition",
                store.queryNextWords("今天", limit = 5).contains("加班")
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun allSchemeSnapshotPick_andPredictionStripFreeze_rejectStaleReorders() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val committed = mutableListOf<String>()
            val state = MutableStateFlow(
                ImeUiState(
                    tabMode = KeyboardTabMode.QWERTY,
                    isFlypyChineseMode = true,
                    activeInputScheme = InputScheme.RIME_PINYIN
                )
            )
            val client = ScriptedRimeClient { raw ->
                RimeContextSnapshot(
                    preedit = raw,
                    rawInput = raw,
                    candidates = listOf(
                        RimeCandidate("你好", "ni hao", isFullCoverage = true),
                        RimeCandidate("拟好", "ni hao", isFullCoverage = true)
                    )
                )
            }
            val engine = RimeInputEngine(
                rimeBridge = client,
                initialScheme = InputScheme.RIME_PINYIN
            )
            val controller = TypingController(
                host = testHost(scope, state, committed),
                defaultRimeEngine = engine,
                settingsOverride = { AppSettings(inputScheme = InputScheme.RIME_PINYIN) }
            ).apply {
                rimeInputEngine = engine
            }

            controller.commitQwertyChar("n")
            controller.commitQwertyChar("i")
            val validSnapshot = state.value

            // Stale candidate text mismatch rejected on 26-key Full Pinyin!
            assertFalse(controller.pickCandidateWithSnapshot(0, "拟好", validSnapshot))
            assertTrue(committed.isEmpty())

            // Stale revision mismatch rejected on 26-key Full Pinyin!
            assertFalse(
                controller.pickCandidateWithSnapshot(
                    0,
                    "你好",
                    validSnapshot.copy(flypy14InputRevision = validSnapshot.flypy14InputRevision - 1)
                )
            )
            assertTrue(committed.isEmpty())

            // Exact matching snapshot commits cleanly on 26-key Full Pinyin!
            assertTrue(controller.pickCandidateWithSnapshot(0, "你好", validSnapshot))
            assertEquals(listOf("你好"), committed)

            // StripTouchSnapshotGuard rejects click after candidate reorder
            val guard = StripTouchSnapshotGuard()
            val c1 = listOf(FlypyCandidate("你好"), FlypyCandidate("拟好"))
            val c2 = listOf(FlypyCandidate("拟好"), FlypyCandidate("你好"))
            guard.onPointerDown("ni", "ni", "", c1)
            assertFalse(guard.shouldAcceptClick(0, "拟好", "ni", "ni", "", c2))
            guard.onPointerDown("ni", "ni", "", c1)
            assertTrue(guard.shouldAcceptClick(0, "你好", "ni", "ni", "", c1))

            // PredictionCoordinator.freezePredictions() cancels in-flight async prediction reorder
            val pendingPredTasks = ArrayList<Runnable>()
            val predState = MutableStateFlow(ImeUiState(isFlypyChineseMode = true))
            val predCoord = PredictionCoordinator(
                scope = scope,
                stateFlow = predState,
                settingsProvider = { AppSettings(predictionEnabled = true) },
                neuralSentenceScorer = NeuralSentenceScorer { _, words ->
                    FloatArray(words.size) { idx -> if (idx == words.lastIndex) -0.1f else -5.0f }
                },
                neuralAsyncDispatcher = { pendingPredTasks.add(it) }
            )
            predCoord.onWordCommitted("今天", isComposing = false)
            val initialPreds = predState.value.predictionCandidates.map { it.text }
            assertTrue(initialPreds.size >= 2)
            assertEquals(1, pendingPredTasks.size)

            // Touching prediction strip freezes visible order before async neural finishes
            PredictionCoordinator.notifyStripTouched()
            pendingPredTasks.forEach { it.run() }
            assertEquals(initialPreds, predState.value.predictionCandidates.map { it.text })

            // Snapshot-verified prediction selection rejects mismatched text
            assertNull(predCoord.selectPredictionCandidate(0, expectedText = "完全不匹配"))
            assertEquals(initialPreds[0], predCoord.selectPredictionCandidate(0, expectedText = initialPreds[0]))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun flypy14LetterKeyCancelSlop_cancelsOutOfBoundsDragsWhilePreservingTapsAndSwipes() {
        val w = 100f
        val h = 80f
        val swipe = 24f
        val cancelSlop = 36f
        val swipeCancel = 90f

        // Inside key -> TAP
        assertEquals(
            Flypy14Gesture.TAP,
            resolveFlypy14LetterKeyGesture(50f, 40f, 50f, 40f, w, h, swipe, cancelSlop, isDual = true, hasTopSymbol = true, swipeCancel)
        )
        // Slight thumb drift below key (< cancelSlop) -> forgiving TAP
        assertEquals(
            Flypy14Gesture.TAP,
            resolveFlypy14LetterKeyGesture(50f, h + 15f, 50f, 40f, w, h, swipe, cancelSlop, isDual = true, hasTopSymbol = true, swipeCancel)
        )
        // Dragging far below key (> cancelSlop) -> CANCELLED (no stray tap!)
        assertEquals(
            Flypy14Gesture.CANCELLED,
            resolveFlypy14LetterKeyGesture(50f, h + 50f, 50f, 40f, w, h, swipe, cancelSlop, isDual = true, hasTopSymbol = true, swipeCancel)
        )
        // Dragging sideways far off solo key (L/M, isDual = false) -> CANCELLED
        assertEquals(
            Flypy14Gesture.CANCELLED,
            resolveFlypy14LetterKeyGesture(w + 50f, 40f, 50f, 40f, w, h, swipe, cancelSlop, isDual = false, hasTopSymbol = true, swipeCancel)
        )
        // Dual key intentional left/right swipe & up swipe preserved
        assertEquals(
            Flypy14Gesture.LEFT,
            resolveFlypy14LetterKeyGesture(10f, 40f, 50f, 40f, w, h, swipe, cancelSlop, isDual = true, hasTopSymbol = true, swipeCancel)
        )
        assertEquals(
            Flypy14Gesture.RIGHT,
            resolveFlypy14LetterKeyGesture(w + 15f, 40f, 50f, 40f, w, h, swipe, cancelSlop, isDual = true, hasTopSymbol = true, swipeCancel)
        )
        assertEquals(
            Flypy14Gesture.UP,
            resolveFlypy14LetterKeyGesture(50f, -15f, 50f, 40f, w, h, swipe, cancelSlop, isDual = true, hasTopSymbol = true, swipeCancel)
        )
        // Wildly dragging beyond swipeCancelSlop cancels even a directional swipe
        assertEquals(
            Flypy14Gesture.CANCELLED,
            resolveFlypy14LetterKeyGesture(w + 120f, 40f, 50f, 40f, w, h, swipe, cancelSlop, isDual = true, hasTopSymbol = true, swipeCancel)
        )
    }

    @Test
    fun phase1SingleFrameSilentFusion_l1Within16msEmitsFusedFrame1_andSpaceCommitsIn0ms() {
        val pendingNeural = ArrayList<Runnable>()
        val scheduledTimers = ArrayList<Pair<Long, Runnable>>()
        val timerCancelled = AtomicBoolean(false)
        val uiNotifications = AtomicInteger(0)

        val client = ScriptedRimeClient { raw ->
            RimeContextSnapshot(
                preedit = raw,
                rawInput = raw,
                candidates = listOf(
                    RimeCandidate("不住的也", "bu zhu de ye", isSentence = true, isFullCoverage = true),
                    RimeCandidate("你住的也", "ni zhu de ye", isSentence = true, isFullCoverage = true)
                )
            )
        }
        val engine = RimeInputEngine(
            rimeBridge = client,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralSentenceScorer = NeuralSentenceScorer { _, words ->
                FloatArray(words.size) { if (words[it] == "你住的也") -1.0f else -5.0f }
            },
            neuralAsyncDispatcher = { pendingNeural.add(it) }
        ).apply {
            singleFrameFusionWindowMs = RimeInputEngine.SINGLE_FRAME_FUSION_WINDOW_MS
            singleFrameFusionSchedulerOverride = Flypy14AdaptiveScheduler { delayMs, task ->
                scheduledTimers.add(delayMs to task)
                Flypy14ScheduledTask { timerCancelled.set(true) }
            }
            onAsyncCandidatesUpdated = { uiNotifications.incrementAndGet() }
        }

        engine.onKey(KeyInput.CharKey('B'))
        assertTrue(engine.isAwaitingSilentFrame)
        assertFalse(engine.slot0Pinned)
        assertEquals(1, scheduledTimers.size)
        assertEquals(16L, scheduledTimers[0].first)
        // Pass-1 raw candidates are NOT flashed yet during the 16ms silent fusion window
        assertTrue(engine.state.value.candidates.isEmpty())
        assertTrue(engine.state.value.isComposing)

        // L1 completes within 16ms -> claims silent frame, cancels timer, publishes fused Frame 1, locks slot0!
        pendingNeural.removeAt(0).run()
        assertFalse(engine.isAwaitingSilentFrame)
        assertTrue(engine.slot0Pinned)
        assertTrue(timerCancelled.get())
        assertEquals("你住的也", engine.state.value.candidates.first().text)
        assertEquals(1, uiNotifications.get())

        // Stale 16ms timer firing later is a strict no-op
        scheduledTimers[0].second.run()
        assertEquals("你住的也", engine.state.value.candidates.first().text)

        // Space commits visible slot0 in 0ms
        val res = engine.onKey(KeyInput.Space)
        assertEquals(EngineResult.Commit("你住的也", remainComposing = false), res)
    }

    @Test
    fun phase1SingleFrameSilentFusion_lateL1After16msNeverSwapsVisibleSlot0_refinesSlot1ToN() {
        val pendingNeural = ArrayList<Runnable>()
        val scheduledTimers = ArrayList<Runnable>()

        val client = ScriptedRimeClient { raw ->
            RimeContextSnapshot(
                preedit = raw,
                rawInput = raw,
                candidates = listOf(
                    RimeCandidate("不住的也", "bu zhu de ye", isSentence = true, isFullCoverage = true),
                    RimeCandidate("不知的也", "bu zhi de ye", isSentence = true, isFullCoverage = true),
                    RimeCandidate("你住的也", "ni zhu de ye", isSentence = true, isFullCoverage = true)
                )
            )
        }
        val engine = RimeInputEngine(
            rimeBridge = client,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralSentenceScorer = NeuralSentenceScorer { _, words ->
                FloatArray(words.size) {
                    when (words[it]) {
                        "你住的也" -> -0.8f
                        "不住的也" -> -3.5f
                        else -> -5.0f
                    }
                }
            },
            neuralAsyncDispatcher = { pendingNeural.add(it) }
        ).apply {
            singleFrameFusionWindowMs = 16L
            singleFrameFusionSchedulerOverride = Flypy14AdaptiveScheduler { _, task ->
                scheduledTimers.add(task)
                Flypy14ScheduledTask { }
            }
        }

        engine.onKey(KeyInput.CharKey('B'))
        assertTrue(engine.isAwaitingSilentFrame)
        assertFalse(engine.slot0Pinned)

        // 16ms timer fires BEFORE L1 finishes -> Frame 1 emits Pass-1 and pins slot0!
        scheduledTimers.removeAt(0).run()
        assertFalse(engine.isAwaitingSilentFrame)
        assertTrue(engine.slot0Pinned)
        assertEquals("不住的也", engine.state.value.candidates[0].text)

        // Late L1 arrives with superior winner "你住的也" -> MUST NOT swap visible slot0; refines slot1..N only!
        pendingNeural.removeAt(0).run()
        val afterLateL1 = engine.state.value.candidates.map { it.text }
        assertEquals("不住的也", afterLateL1[0])
        assertEquals("你住的也", afterLateL1[1])
        assertEquals(afterLateL1.distinct().size, afterLateL1.size)

        // Space strictly commits visible slot0 ("不住的也") -> WYSIWYG!
        val res = engine.onKey(KeyInput.Space)
        assertEquals(EngineResult.Commit("不住的也", remainComposing = false), res)
    }

    @Test
    fun phase1WysiwygSpace_pinnedCommitsIn0ms_unseenWaitsUpTo20msForL1() {
        // Part A: Frame 1 already painted (slot0Pinned = true) -> Space commits visible slot0 in 0ms
        // without waiting on a slow background L1 worker.
        val workerStarted = CountDownLatch(1)
        val releaseSlowWorker = CountDownLatch(1)
        val slowQueue = LinkedBlockingQueue<Runnable>()
        val clientA = ScriptedRimeClient { raw ->
            RimeContextSnapshot(
                preedit = raw,
                rawInput = raw,
                candidates = listOf(
                    RimeCandidate("不住的也", "bu zhu de ye", isSentence = true, isFullCoverage = true),
                    RimeCandidate("你住的也", "ni zhu de ye", isSentence = true, isFullCoverage = true)
                )
            )
        }
        val engineA = RimeInputEngine(
            rimeBridge = clientA,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralSentenceScorer = NeuralSentenceScorer { _, words ->
                workerStarted.countDown()
                releaseSlowWorker.await(2, TimeUnit.SECONDS)
                FloatArray(words.size) { if (words[it] == "你住的也") -1.0f else -5.0f }
            },
            neuralAsyncDispatcher = { slowQueue.add(it) }
        )

        engineA.onKey(KeyInput.CharKey('B'))
        // UI draws Frame 1 -> pins slot0!
        RimeInputEngine.notifyUiFrameRendered(engineA.state.value.rawCode, engineA.state.value.candidates)
        assertTrue(engineA.slot0Pinned)

        val bgThreadA = Thread { slowQueue.poll()?.run() }.apply { start() }
        assertTrue(workerStarted.await(2, TimeUnit.SECONDS))

        val t0 = System.nanoTime()
        val spaceResA = engineA.onKey(KeyInput.Space)
        val elapsedMsA = (System.nanoTime() - t0) / 1_000_000L
        val workerStillBlockedOnReturn = releaseSlowWorker.count == 1L
        releaseSlowWorker.countDown()
        bgThreadA.join(2_000)

        assertEquals(EngineResult.Commit("不住的也", remainComposing = false), spaceResA)
        assertTrue("Pinned slot0 Space must return before slow L1 worker unblocks", workerStillBlockedOnReturn)
        assertTrue(
            "Pinned slot0 Space must commit in ~0ms without waiting on L1 (elapsed=${elapsedMsA}ms)",
            elapsedMsA < 200L
        )

        // Part B: Rapid blind-typing Space BEFORE Frame 1 painted (slot0Pinned = false) ->
        // waits up to NEURAL_SPACE_UNSEEN_WAIT_MS (20ms) and commits L1 winner.
        val unseenQueue = LinkedBlockingQueue<Runnable>()
        val workerEnteredB = CountDownLatch(1)
        val clientB = ScriptedRimeClient { raw ->
            RimeContextSnapshot(
                preedit = raw,
                rawInput = raw,
                candidates = listOf(
                    RimeCandidate("不住的也", "bu zhu de ye", isSentence = true, isFullCoverage = true),
                    RimeCandidate("你住的也", "ni zhu de ye", isSentence = true, isFullCoverage = true)
                )
            )
        }
        val engineB = RimeInputEngine(
            rimeBridge = clientB,
            initialScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
            neuralSentenceScorer = NeuralSentenceScorer { _, words ->
                workerEnteredB.countDown()
                Thread.sleep(4L)
                FloatArray(words.size) { if (words[it] == "你住的也") -1.0f else -5.0f }
            },
            neuralAsyncDispatcher = { unseenQueue.add(it) }
        ).apply {
            singleFrameFusionWindowMs = 16L
            singleFrameFusionSchedulerOverride = Flypy14AdaptiveScheduler { _, _ ->
                // Timer has NOT fired yet when rapid Space arrives
                Flypy14ScheduledTask { }
            }
        }
        engineB.onKey(KeyInput.CharKey('B'))
        assertFalse(engineB.slot0Pinned)
        assertTrue(engineB.isAwaitingSilentFrame)

        val bgThreadB = Thread { unseenQueue.poll()?.run() }.apply { start() }
        assertTrue(workerEnteredB.await(2, TimeUnit.SECONDS))
        val spaceResB = engineB.onKey(KeyInput.Space)
        bgThreadB.join(2_000)
        assertEquals(EngineResult.Commit("你住的也", remainComposing = false), spaceResB)
        assertEquals(20L, RimeInputEngine.NEURAL_SPACE_UNSEEN_WAIT_MS)
    }
}

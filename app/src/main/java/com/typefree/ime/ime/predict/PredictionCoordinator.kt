package com.typefree.ime.ime.predict

import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.DefaultPresets
import com.typefree.ime.data.ToneStyle
import com.typefree.ime.ime.ImeLogic
import com.typefree.ime.ime.ImeUiState
import com.typefree.ime.ime.KeyboardTabMode
import com.typefree.ime.ime.engine.CandidateContextReranker
import com.typefree.ime.ime.engine.NeuralSentenceScorer
import com.typefree.ime.ime.flypy.FlypyCandidate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ln

/**
 * Coordinates L1 ([StaticPredictor]), L2 ([PredictionStore]), and L3 ([AiSentenceCompleter])
 * predictions, domain-heat & optional local neural reranking, backspace negative-feedback undo,
 * auto-dismiss lifecycle rules, and incognito protection for TypeFree.
 */
class PredictionCoordinator(
    private val scope: CoroutineScope,
    private val stateFlow: MutableStateFlow<ImeUiState>,
    private val settingsProvider: () -> AppSettings = { AppSettings() },
    private val activeStyleResolver: (packageName: String, inputType: Int) -> ToneStyle = { _, _ ->
        DefaultPresets.defaultStyles().first()
    },
    private val surroundingTextReader: (maxChars: Int) -> String = { "" },
    val predictionStore: PredictionStore = PredictionStore.inMemory(),
    val staticPredictor: StaticPredictor = StaticPredictor(),
    val aiSentenceCompleter: AiSentenceCompleter = AiSentenceCompleter(scope = scope),
    private val idleDismissMs: Long = DEFAULT_IDLE_DISMISS_MS,
    private val maxCandidates: Int = DEFAULT_MAX_CANDIDATES,
    private val domainHeatScorer: ((String) -> Int)? = null,
    private val neuralSentenceScorer: NeuralSentenceScorer? = null,
    private val neuralAsyncDispatcher: ((Runnable) -> Unit)? = null,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
    private val nativePhrasePredictor: ((precedingContext: String, maxResults: Int, incognito: Boolean) -> List<String>)? = null
) {

    private data class PendingLearningUndo(
        val prevPrevWord: String?,
        val prevWord: String,
        val nextWord: String,
        val recordedAtMs: Long,
        var remainingCharsToDelete: Int,
        val recordedBigram: Boolean,
        val recordedTrigram: Boolean
    )

    private data class MergedPredictionEntry(
        val word: String,
        val l2DecayedScore: Double,
        val isTrigram: Boolean,
        val domainHeat: Int
    )

    @Volatile
    var lastCommittedWord: String? = null
        internal set

    @Volatile
    var secondLastCommittedWord: String? = null
        internal set

    @Volatile
    var isIncognitoMode: Boolean = false
        private set

    private var idleDismissJob: Job? = null
    private val predictionGeneration = AtomicLong(0L)
    private val undoLock = Any()
    private var pendingLearningUndo: PendingLearningUndo? = null
    private val recentlyRevertedTransitions = LinkedHashSet<Pair<String, String>>(MAX_REVERTED_TRANSITIONS * 2)

    init {
        registerActiveCoordinator(this)
        // Observe panel / mode transitions on stateFlow so switching tabs or opening
        // Clipboard / ToolPanel automatically exits prediction mode.
        val initial = stateFlow.value
        var lastTab: KeyboardTabMode = initial.tabMode
        var lastClipboard: Boolean = initial.isClipboardOpen
        var lastToolPanel: Boolean = initial.isToolPanelOpen
        var lastChineseMode: Boolean = initial.isFlypyChineseMode
        scope.launch {
            stateFlow.collect { curr ->
                val tabChanged = curr.tabMode != lastTab
                val clipboardOpened = !lastClipboard && curr.isClipboardOpen
                val toolPanelOpened = !lastToolPanel && curr.isToolPanelOpen
                val exitedChinese = lastChineseMode && !curr.isFlypyChineseMode

                lastTab = curr.tabMode
                lastClipboard = curr.isClipboardOpen
                lastToolPanel = curr.isToolPanelOpen
                lastChineseMode = curr.isFlypyChineseMode

                if (tabChanged || clipboardOpened || toolPanelOpened || exitedChinese) {
                    if (curr.predictionCandidates.isNotEmpty() ||
                        curr.aiCompletionSuggestion != null ||
                        idleDismissJob?.isActive == true ||
                        aiSentenceCompleter.isPending
                    ) {
                        onPanelSwitched()
                    } else {
                        secondLastCommittedWord = null
                        lastCommittedWord = null
                    }
                }
            }
        }
    }

    private fun effectiveIncognito(): Boolean {
        return isIncognitoMode ||
            stateFlow.value.isIncognitoMode ||
            predictionStore.isIncognitoMode ||
            settingsProvider().manualIncognitoMode
    }

    fun setIncognitoMode(incognito: Boolean) {
        isIncognitoMode = incognito
        predictionStore.isIncognitoMode = incognito
        if (incognito) {
            predictionGeneration.incrementAndGet()
            synchronized(undoLock) {
                pendingLearningUndo = null
                recentlyRevertedTransitions.clear()
            }
            secondLastCommittedWord = null
            lastCommittedWord = null
            aiSentenceCompleter.cancel()
            stateFlow.update {
                it.copy(
                    isIncognitoMode = true,
                    aiCompletionSuggestion = null
                )
            }
        } else {
            stateFlow.update {
                it.copy(isIncognitoMode = false)
            }
        }
    }

    /**
     * Merges L2 personal trigrams & bigrams ([PredictionStore]) with L1 static predictions
     * ([StaticPredictor]) and optional session domain heat:
     * - Fresh L2 (`decayedScore >= L2_FRESH_THRESHOLD`) ranks ahead of L1.
     * - L1 candidates receive bounded domain-heat adjustment when active.
     * - Stale low-decay L2 (`decayedScore < L2_FRESH_THRESHOLD`) falls behind top L1 collocations.
     * - Transitions recently rolled back via backspace undo are suppressed for the session.
     */
    fun mergePredictions(
        prevWord: String,
        limit: Int = maxCandidates,
        prevPrevWord: String? = secondLastCommittedWord,
        nowMs: Long = nowMsProvider()
    ): List<FlypyCandidate> {
        return buildMergedPredictionPool(
            prevWord = prevWord,
            limit = limit,
            prevPrevWord = prevPrevWord,
            nowMs = nowMs
        ).map { FlypyCandidate(text = it.word) }
    }

    private fun buildMergedPredictionPool(
        prevWord: String,
        limit: Int,
        prevPrevWord: String?,
        nowMs: Long
    ): List<MergedPredictionEntry> {
        if (limit <= 0) return emptyList()
        val cleanPrev = prevWord.trim()
        if (!PredictionStore.isValidWord(cleanPrev)) return emptyList()

        val queryLimit = maxOf(limit * 2, NEURAL_PREDICT_POOL_SIZE)
        val l2Scored = predictionStore.queryScoredNextWordsWithContext(
            prevPrevWord = prevPrevWord,
            prevWord = cleanPrev,
            limit = queryLimit,
            nowMs = nowMs
        )
        val l1Raw = staticPredictor.predictWords(cleanPrev, limit = queryLimit)

        val revertedSnapshot = synchronized(undoLock) {
            if (recentlyRevertedTransitions.isEmpty()) emptySet() else recentlyRevertedTransitions.toHashSet()
        }

        val freshL2 = ArrayList<ScoredPredictionWord>(l2Scored.size)
        val staleL2 = ArrayList<ScoredPredictionWord>(l2Scored.size)
        for (item in l2Scored) {
            val trimmed = item.word.trim()
            if (trimmed.isEmpty() || !PredictionStore.isValidWord(trimmed)) continue
            if ((cleanPrev to trimmed) in revertedSnapshot) continue
            if (item.decayedScore >= L2_FRESH_THRESHOLD) {
                freshL2.add(item.copy(word = trimmed))
            } else {
                staleL2.add(item.copy(word = trimmed))
            }
        }

        val l1Entries = ArrayList<Pair<String, Int>>(l1Raw.size)
        var anyL1Heat = false
        for (raw in l1Raw) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || !PredictionStore.isValidWord(trimmed)) continue
            if ((cleanPrev to trimmed) in revertedSnapshot) continue
            val heat = domainHeatScorer?.invoke(trimmed)?.coerceAtLeast(0) ?: 0
            if (heat > 0) anyL1Heat = true
            l1Entries.add(trimmed to heat)
        }
        val orderedL1 = if (anyL1Heat && l1Entries.size >= 2) {
            l1Entries.withIndex()
                .sortedWith(
                    compareByDescending<IndexedValue<Pair<String, Int>>> { iv ->
                        val base = (L1_BASE_RANK_SCORE - iv.index * L1_RANK_STEP).coerceAtLeast(0)
                        base + iv.value.second
                    }.thenBy { it.index }
                )
                .map { it.value }
        } else {
            l1Entries
        }

        val merged = ArrayList<MergedPredictionEntry>(limit)
        val seen = HashSet<String>(limit * 2)
        seen.add(cleanPrev) // Exclude self-repetition

        for (item in freshL2) {
            if (seen.add(item.word)) {
                val heat = domainHeatScorer?.invoke(item.word)?.coerceAtLeast(0) ?: 0
                merged.add(
                    MergedPredictionEntry(
                        word = item.word,
                        l2DecayedScore = item.decayedScore,
                        isTrigram = item.isTrigram,
                        domainHeat = heat
                    )
                )
                if (merged.size >= limit) return merged
            }
        }

        for ((word, heat) in orderedL1) {
            if (seen.add(word)) {
                merged.add(
                    MergedPredictionEntry(
                        word = word,
                        l2DecayedScore = 0.0,
                        isTrigram = false,
                        domainHeat = heat
                    )
                )
                if (merged.size >= limit) return merged
            }
        }

        for (item in staleL2) {
            if (seen.add(item.word)) {
                val heat = domainHeatScorer?.invoke(item.word)?.coerceAtLeast(0) ?: 0
                merged.add(
                    MergedPredictionEntry(
                        word = item.word,
                        l2DecayedScore = item.decayedScore,
                        isTrigram = item.isTrigram,
                        domainHeat = heat
                    )
                )
                if (merged.size >= limit) return merged
            }
        }

        return merged
    }

    /**
     * Called when a word or symbol is committed from the input engine or prediction bar.
     */
    fun onWordCommitted(committedText: String, isComposing: Boolean = false) {
        val gen = predictionGeneration.incrementAndGet()
        aiSentenceCompleter.cancel()
        cancelIdleTimer()

        val trimmed = committedText.trim()
        if (trimmed.isEmpty()) {
            dismissPredictions(resetChain = false)
            return
        }

        // 0. Email `@` trigger -> suggest common email domain suffixes without polluting n-gram store or firing L3 AI
        if (trimmed.endsWith("@")) {
            synchronized(undoLock) { pendingLearningUndo = null }
            secondLastCommittedWord = null
            lastCommittedWord = null
            val settings = settingsProvider()
            val isPasswordField = ImeLogic.isPasswordEditorInputType(stateFlow.value.currentInputType)
            val domainPredictions = if (!isComposing && settings.predictionEnabled && !isPasswordField) {
                EMAIL_DOMAIN_SUGGESTIONS.take(maxCandidates).map { FlypyCandidate(text = it) }
            } else {
                emptyList()
            }
            stateFlow.update {
                it.copy(
                    predictionCandidates = domainPredictions,
                    aiCompletionSuggestion = null
                )
            }
            if (domainPredictions.isNotEmpty()) {
                restartIdleTimer()
            }
            return
        }

        // 1. Pure punctuation / symbol input -> break bigram/trigram chain and exit prediction bar immediately
        if (PredictionStore.isPunctuationOrSymbolOnly(trimmed)) {
            onPunctuationCommitted()
            return
        }

        val nowMs = nowMsProvider()

        // 2. Word + trailing punctuation (e.g. "你好，" from comma/period top-up) -> record n-gram then break chain
        val leadingWord = trimmed.dropLastWhile { PredictionStore.isPunctuationChar(it) }.trim()
        if (leadingWord.length < trimmed.length) {
            val prev = lastCommittedWord
            val prevPrev = secondLastCommittedWord
            val isLongSentence = isLongPureCjkSentence(leadingWord)
            if (!effectiveIncognito() && !isLongSentence && prev != null && PredictionStore.isValidWord(leadingWord)) {
                predictionStore.recordBigram(prev, leadingWord, isIncognito = false, nowMs = nowMs)
                if (prevPrev != null) {
                    predictionStore.recordTrigram(prevPrev, prev, leadingWord, isIncognito = false, nowMs = nowMs)
                }
            }
            onPunctuationCommitted()
            return
        }

        // 3. Normal committed word or assembled long sentence
        val isValid = PredictionStore.isValidWord(trimmed)
        val anchorWord: String
        val anchorPrevPrev: String?
        if (isValid) {
            if (isLongPureCjkSentence(trimmed)) {
                // Avoid polluting L2 personal n-gram table with one-off 5+ char full sentences;
                // anchor predictions & upcoming chain on the semantic tail phrase instead.
                val (tailPrev, tailWord) = staticPredictor.resolveSemanticTailPair(trimmed)
                secondLastCommittedWord = tailPrev
                lastCommittedWord = tailWord
                anchorWord = tailWord
                anchorPrevPrev = tailPrev
                synchronized(undoLock) { pendingLearningUndo = null }
            } else {
                val prev = lastCommittedWord
                val prevPrev = secondLastCommittedWord
                var recBi = false
                var recTri = false
                if (!effectiveIncognito() && prev != null) {
                    recBi = predictionStore.recordBigram(prev, trimmed, isIncognito = false, nowMs = nowMs)
                    if (prevPrev != null) {
                        recTri = predictionStore.recordTrigram(prevPrev, prev, trimmed, isIncognito = false, nowMs = nowMs)
                    }
                    if (recBi || recTri) {
                        synchronized(undoLock) {
                            recentlyRevertedTransitions.remove(prev to trimmed)
                            pendingLearningUndo = PendingLearningUndo(
                                prevPrevWord = prevPrev,
                                prevWord = prev,
                                nextWord = trimmed,
                                recordedAtMs = nowMs,
                                remainingCharsToDelete = trimmed.length,
                                recordedBigram = recBi,
                                recordedTrigram = recTri
                            )
                        }
                    } else {
                        synchronized(undoLock) { pendingLearningUndo = null }
                    }
                } else {
                    synchronized(undoLock) { pendingLearningUndo = null }
                }
                secondLastCommittedWord = prev
                lastCommittedWord = trimmed
                anchorWord = trimmed
                anchorPrevPrev = prev
            }
        } else {
            synchronized(undoLock) { pendingLearningUndo = null }
            secondLastCommittedWord = null
            lastCommittedWord = null
            anchorWord = ""
            anchorPrevPrev = null
        }

        if (isComposing) {
            stateFlow.update {
                it.copy(
                    predictionCandidates = emptyList(),
                    aiCompletionSuggestion = null
                )
            }
            return
        }

        val settings = settingsProvider()
        val candidatePool = if (settings.predictionEnabled && isValid && anchorWord.isNotEmpty()) {
            buildMergedPredictionPool(
                prevWord = anchorWord,
                limit = maxOf(maxCandidates, NEURAL_PREDICT_POOL_SIZE),
                prevPrevWord = anchorPrevPrev,
                nowMs = nowMs
            )
        } else {
            emptyList()
        }
        val nextPredictions = candidatePool.take(maxCandidates).map { FlypyCandidate(text = it.word) }

        stateFlow.update {
            it.copy(
                predictionCandidates = nextPredictions,
                aiCompletionSuggestion = null
            )
        }

        val incognito = effectiveIncognito()
        val surroundingForContext = if (!incognito && (candidatePool.size >= 2 || settings.aiCompletionEnabled || nativePhrasePredictor != null)) {
            surroundingTextReader(AiSentenceCompleter.MAX_CONTEXT_CHARS)
        } else {
            ""
        }

        if (!incognito && settings.predictionEnabled && nativePhrasePredictor != null && (surroundingForContext.isNotBlank() || anchorWord.isNotEmpty())) {
            val ctx = surroundingForContext.trimEnd().takeIf { it.isNotEmpty() }?.takeLast(64)
                ?: buildString {
                    if (!anchorPrevPrev.isNullOrEmpty()) append(anchorPrevPrev)
                    append(anchorWord)
                }
            scheduleNativeGenerativePredictions(
                gen = gen,
                precedingContext = ctx,
                fallbackPool = candidatePool,
                incognito = false,
                fallbackToNeuralRerank = candidatePool.size >= 2 && neuralSentenceScorer != null
            )
        } else if (!incognito && candidatePool.size >= 2 && neuralSentenceScorer != null) {
            val neuralCtx = surroundingForContext
                .trimEnd()
                .takeIf { it.isNotEmpty() }
                ?.takeLast(CandidateContextReranker.MAX_NEURAL_CONTEXT_CHARS)
                ?: buildString {
                    if (!anchorPrevPrev.isNullOrEmpty()) append(anchorPrevPrev)
                    append(anchorWord)
                }
            scheduleNeuralPredictionRerank(
                gen = gen,
                neuralContext = neuralCtx,
                pool = candidatePool
            )
        }

        val shouldRunAi = settings.aiCompletionEnabled && !incognito && isValid
        if (shouldRunAi) {
            val contextWindow = if (surroundingForContext.isNotBlank()) surroundingForContext else trimmed
            val uiSnap = stateFlow.value
            val activeStyle = activeStyleResolver(uiSnap.targetPackage, uiSnap.currentInputType)
            aiSentenceCompleter.scheduleCompletion(
                contextBeforeCursor = contextWindow,
                settings = settings,
                activeStyle = activeStyle,
                targetAppName = uiSnap.targetAppName,
                isIncognitoMode = incognito,
                onResult = { suggestion ->
                    if (!stateFlow.value.isFlypyComposing) {
                        stateFlow.update { curr ->
                            curr.copy(aiCompletionSuggestion = suggestion)
                        }
                        if (!suggestion.isNullOrBlank()) {
                            restartIdleTimer()
                        }
                    }
                }
            )
        }

        if (nextPredictions.isNotEmpty() || shouldRunAi) {
            restartIdleTimer()
        }
    }

    /**
     * Seeds post-commit predictions on `onStartInputView` or non-composing cursor settle using the
     * trailing Hanzi context before the cursor (Milestone 3 / ADR-009). Strictly skips incognito,
     * password fields, active composing, or trailing punctuation without polluting n-gram history.
     */
    fun onEditorContextSettled(textBeforeCursor: String, isComposing: Boolean = false) {
        if (isComposing) return
        val settings = settingsProvider()
        val uiSnap = stateFlow.value
        if (!settings.predictionEnabled ||
            effectiveIncognito() ||
            ImeLogic.isPasswordEditorInputType(uiSnap.currentInputType) ||
            uiSnap.tabMode != KeyboardTabMode.QWERTY ||
            !uiSnap.isFlypyChineseMode
        ) {
            return
        }
        val trimmed = textBeforeCursor.trimEnd()
        if (trimmed.isEmpty()) return
        val lastCh = trimmed.last()
        if (PredictionStore.isPunctuationChar(lastCh) || lastCh.code !in 0x4E00..0x9FFF) return

        val trailingHanzi = trimmed.takeLastWhile { it.code in 0x4E00..0x9FFF }.takeLast(16)
        if (trailingHanzi.isEmpty()) return
        val (tailPrev, tailWord) = staticPredictor.resolveSemanticTailPair(trailingHanzi)
        if (!PredictionStore.isValidWord(tailWord)) return

        val gen = predictionGeneration.incrementAndGet()
        cancelIdleTimer()
        secondLastCommittedWord = tailPrev
        lastCommittedWord = tailWord

        val pool = buildMergedPredictionPool(
            prevWord = tailWord,
            limit = maxOf(maxCandidates, NEURAL_PREDICT_POOL_SIZE),
            prevPrevWord = tailPrev,
            nowMs = nowMsProvider()
        )
        val seeded = pool.take(maxCandidates).map { FlypyCandidate(text = it.word) }
        if (seeded.isNotEmpty()) {
            stateFlow.update { curr ->
                if (curr.isFlypyComposing) curr else curr.copy(predictionCandidates = seeded)
            }
            restartIdleTimer()
        }
        if (nativePhrasePredictor != null) {
            scheduleNativeGenerativePredictions(
                gen = gen,
                precedingContext = trimmed.takeLast(64),
                fallbackPool = pool,
                incognito = false
            )
        }
    }

    private fun scheduleNativeGenerativePredictions(
        gen: Long,
        precedingContext: String,
        fallbackPool: List<MergedPredictionEntry>,
        incognito: Boolean,
        fallbackToNeuralRerank: Boolean = false
    ) {
        val predictor = nativePhrasePredictor ?: return
        if (incognito || precedingContext.isBlank()) return
        val task = Runnable {
            if (predictionGeneration.get() != gen) return@Runnable
            val generated = runCatching {
                predictor.invoke(precedingContext, maxCandidates, false)
            }.getOrDefault(emptyList())
                .map { it.trim() }
                .filter { it.isNotEmpty() && PredictionStore.isValidWord(it) }
                .distinct()
            if (generated.isEmpty()) {
                if (fallbackToNeuralRerank && predictionGeneration.get() == gen) {
                    scheduleNeuralPredictionRerank(
                        gen = gen,
                        neuralContext = precedingContext.takeLast(CandidateContextReranker.MAX_NEURAL_CONTEXT_CHARS),
                        pool = fallbackPool
                    )
                }
                return@Runnable
            }
            if (predictionGeneration.get() != gen) return@Runnable

            val merged = ArrayList<FlypyCandidate>(maxCandidates)
            val seen = HashSet<String>(maxCandidates * 2)
            // Keep top fresh L2 personal predictions first, then native generative phrases, then L1 fallback
            for (entry in fallbackPool) {
                if (entry.l2DecayedScore >= L2_FRESH_THRESHOLD && seen.add(entry.word)) {
                    merged.add(FlypyCandidate(text = entry.word))
                    if (merged.size >= 2) break
                }
            }
            for (phrase in generated) {
                if (seen.add(phrase)) {
                    merged.add(FlypyCandidate(text = phrase))
                    if (merged.size >= maxCandidates) break
                }
            }
            for (entry in fallbackPool) {
                if (merged.size >= maxCandidates) break
                if (seen.add(entry.word)) {
                    merged.add(FlypyCandidate(text = entry.word))
                }
            }

            if (predictionGeneration.get() != gen) return@Runnable
            stateFlow.update { curr ->
                if (predictionGeneration.get() != gen || curr.isFlypyComposing) {
                    curr
                } else {
                    curr.copy(predictionCandidates = merged)
                }
            }
        }
        val dispatcher = neuralAsyncDispatcher
        if (dispatcher != null) {
            runCatching { dispatcher.invoke(task) }
        } else {
            task.run()
        }
    }

    private fun scheduleNeuralPredictionRerank(
        gen: Long,
        neuralContext: String,
        pool: List<MergedPredictionEntry>
    ) {
        val scorer = neuralSentenceScorer ?: return
        if (pool.size < 2 || neuralContext.isBlank()) return
        val poolTexts = pool.map { it.word }
        val task = Runnable {
            if (predictionGeneration.get() != gen) return@Runnable
            val scores = runCatching {
                scorer.scoreSentences(neuralContext, poolTexts)
            }.getOrNull() ?: return@Runnable
            if (scores.size != pool.size) return@Runnable
            for (s in scores) {
                if (!s.isFinite()) return@Runnable
            }
            if (predictionGeneration.get() != gen) return@Runnable

            val reranked = pool.indices
                .sortedWith(
                    compareByDescending<Int> { idx ->
                        val entry = pool[idx]
                        var fused = scores[idx]
                        if (entry.l2DecayedScore >= 1.0) {
                            val l2Bonus = (0.6 + ln(entry.l2DecayedScore) * 0.5).toFloat().coerceAtMost(1.8f)
                            fused += l2Bonus + if (entry.isTrigram) 0.4f else 0f
                        }
                        if (entry.domainHeat > 0) {
                            fused += (entry.domainHeat.toFloat() / 28.0f).coerceAtMost(1.0f) * 0.35f
                        }
                        fused
                    }.thenBy { it }
                )
                .take(maxCandidates)
                .map { FlypyCandidate(text = pool[it].word) }

            if (predictionGeneration.get() != gen) return@Runnable
            stateFlow.update { curr ->
                if (predictionGeneration.get() != gen || curr.isFlypyComposing || curr.predictionCandidates.isEmpty()) {
                    curr
                } else {
                    curr.copy(predictionCandidates = reranked)
                }
            }
        }
        val dispatcher = neuralAsyncDispatcher
        if (dispatcher != null) {
            runCatching { dispatcher.invoke(task) }
        } else {
            task.run()
        }
    }

    /**
     * Freezes visible post-commit predictions on pointer-down (ADR-009): cancels any in-flight
     * async neural prediction rerank and pauses the idle auto-dismiss timer so items never jump
     * or disappear beneath the user's finger.
     */
    fun freezePredictions() {
        predictionGeneration.incrementAndGet()
        cancelIdleTimer()
    }

    /**
     * Cancels pending L3 AI request, pending neural prediction rerank, and 4s idle timer on any new key press.
     */
    fun onUserKeyPressed() {
        predictionGeneration.incrementAndGet()
        aiSentenceCompleter.cancel()
        cancelIdleTimer()
    }

    /**
     * Called when the user enters `isComposing` (starts typing a new code):
     * exits the prediction bar and cancels L3/idle timer while keeping [lastCommittedWord]
     * so the bigram transition can be learned when the new composing word is committed.
     */
    fun onComposingStarted() {
        synchronized(undoLock) { pendingLearningUndo = null }
        dismissPredictions(resetChain = false)
    }

    /**
     * Punctuation input immediately exits predictions and breaks the [lastCommittedWord] chain.
     */
    fun onPunctuationCommitted() {
        synchronized(undoLock) { pendingLearningUndo = null }
        dismissPredictions(resetChain = true)
    }

    /**
     * Backspace immediately exits predictions and breaks the [lastCommittedWord] chain.
     * When [deletedChars] > 0 (editor deletion, not composing-buffer backspace) and the user deletes
     * through the just-committed word within [LEARNING_UNDO_WINDOW_MS], rolls back the newly learned
     * L2 bigram/trigram transition and temporarily suppresses that transition in predictions.
     */
    fun onBackspacePressed(deletedChars: Int = 1) {
        if (deletedChars > 0 && !effectiveIncognito()) {
            val nowMs = nowMsProvider()
            var toRollback: PendingLearningUndo? = null
            synchronized(undoLock) {
                val pending = pendingLearningUndo
                if (pending != null) {
                    if (nowMs - pending.recordedAtMs <= LEARNING_UNDO_WINDOW_MS) {
                        pending.remainingCharsToDelete -= deletedChars
                        if (pending.remainingCharsToDelete <= 0) {
                            toRollback = pending
                            pendingLearningUndo = null
                            if (recentlyRevertedTransitions.size >= MAX_REVERTED_TRANSITIONS) {
                                val first = recentlyRevertedTransitions.firstOrNull()
                                if (first != null) recentlyRevertedTransitions.remove(first)
                            }
                            recentlyRevertedTransitions.add(pending.prevWord to pending.nextWord)
                        }
                    } else {
                        pendingLearningUndo = null
                    }
                }
            }
            toRollback?.let { rb ->
                if (rb.recordedBigram) {
                    predictionStore.decrementOrRemoveBigram(rb.prevWord, rb.nextWord, isIncognito = false)
                }
                if (rb.recordedTrigram && rb.prevPrevWord != null) {
                    predictionStore.decrementOrRemoveTrigram(
                        rb.prevPrevWord,
                        rb.prevWord,
                        rb.nextWord,
                        isIncognito = false
                    )
                }
            }
        }
        dismissPredictions(resetChain = true)
    }

    /**
     * Switching panels (`selectTabMode`, opening clipboard, opening tool panel) immediately exits predictions.
     */
    fun onPanelSwitched() {
        synchronized(undoLock) { pendingLearningUndo = null }
        dismissPredictions(resetChain = true)
    }

    /**
     * Dismisses the prediction bar (`×` button or auto-exit), clearing `predictionCandidates`
     * and `aiCompletionSuggestion` and restoring the 34dp top bar.
     */
    fun dismissPredictions(resetChain: Boolean = false) {
        predictionGeneration.incrementAndGet()
        aiSentenceCompleter.cancel()
        cancelIdleTimer()
        if (resetChain) {
            secondLastCommittedWord = null
            lastCommittedWord = null
        }
        stateFlow.update {
            if (it.predictionCandidates.isEmpty() && it.aiCompletionSuggestion == null) {
                it
            } else {
                it.copy(
                    predictionCandidates = emptyList(),
                    aiCompletionSuggestion = null
                )
            }
        }
    }

    /**
     * Selects the prediction candidate at [index], advancing the prediction chain to the selected word.
     * Returns the selected word text, or `null` if [index] is out of bounds.
     */
    fun selectPredictionCandidate(index: Int): String? {
        return selectPredictionCandidate(index = index, expectedText = null)
    }

    /**
     * Snapshot-verified prediction candidate selection: validates that the current prediction at
     * [index] still matches [expectedText] (when non-null) before advancing the prediction chain.
     */
    fun selectPredictionCandidate(index: Int, expectedText: String?): String? {
        val picked = stateFlow.value.predictionCandidates.getOrNull(index)?.text ?: return null
        if (expectedText != null && picked != expectedText) return null
        onWordCommitted(committedText = picked, isComposing = false)
        return picked
    }

    /**
     * Adopts the full L3 AI completion suggestion and clears the prediction bar.
     * Returns the adopted suggestion text, or `null` if none is present.
     */
    fun selectAiCompletion(): String? {
        val suggestion = stateFlow.value.aiCompletionSuggestion?.takeIf { it.isNotBlank() } ?: return null
        dismissPredictions(resetChain = true)
        return suggestion
    }

    /**
     * Exposed for deterministic testing or timer callback when 4s idle window elapses.
     */
    fun onIdleTimeout() {
        dismissPredictions(resetChain = false)
    }

    private fun restartIdleTimer() {
        cancelIdleTimer()
        if (idleDismissMs <= 0L) return
        idleDismissJob = scope.launch {
            delay(idleDismissMs)
            onIdleTimeout()
        }
    }

    private fun cancelIdleTimer() {
        idleDismissJob?.cancel()
        idleDismissJob = null
    }

    companion object {
        private val activeCoordinatorsLock = Any()
        private val activeCoordinators = ArrayList<WeakReference<PredictionCoordinator>>()

        private fun registerActiveCoordinator(coordinator: PredictionCoordinator) {
            synchronized(activeCoordinatorsLock) {
                val iter = activeCoordinators.iterator()
                while (iter.hasNext()) {
                    if (iter.next().get() == null) {
                        iter.remove()
                    }
                }
                activeCoordinators.add(WeakReference(coordinator))
            }
        }

        /**
         * Pointer-down freeze hook called by `PredictionCandidateBar` so in-flight async neural
         * prediction reordering is halted immediately before touch release.
         */
        fun notifyStripTouched() {
            val snapshot = synchronized(activeCoordinatorsLock) {
                val alive = ArrayList<PredictionCoordinator>(activeCoordinators.size)
                val iter = activeCoordinators.iterator()
                while (iter.hasNext()) {
                    val c = iter.next().get()
                    if (c == null) {
                        iter.remove()
                    } else {
                        alive.add(c)
                    }
                }
                alive
            }
            for (c in snapshot) {
                c.freezePredictions()
            }
        }

        /** Default idle dismiss timeout (`0L` = disabled in Engine v2; predictions stay visible until acted on). */
        const val DEFAULT_IDLE_DISMISS_MS: Long = 0L
        /** Legacy 4s idle dismiss constant retained for explicit timeout tests & backward compatibility. */
        const val IDLE_DISMISS_MS: Long = 4_000L
        const val DEFAULT_MAX_CANDIDATES: Int = 8
        const val NEURAL_PREDICT_POOL_SIZE: Int = 12
        const val L2_FRESH_THRESHOLD: Double = 0.5
        const val L1_BASE_RANK_SCORE: Int = 40
        const val L1_RANK_STEP: Int = 4
        const val LEARNING_UNDO_WINDOW_MS: Long = 5_000L
        const val MAX_REVERTED_TRANSITIONS: Int = 16

        private fun isLongPureCjkSentence(text: String): Boolean {
            return text.length > StaticPredictor.MAX_ATOMIC_WORD_LEN &&
                text.all { ch -> ch.code in 0x4E00..0x9FFF }
        }

        val EMAIL_DOMAIN_SUGGESTIONS: List<String> = listOf(
            "qq.com",
            "outlook.com",
            "gmail.com",
            "foxmail.com",
            "163.com",
            "126.com",
            "icloud.com",
            "sina.com"
        )

        private val EMAIL_DOMAIN_SUGGESTION_SET: Set<String> = EMAIL_DOMAIN_SUGGESTIONS.toSet()

        fun isEmailDomainSuggestion(text: String): Boolean {
            return text in EMAIL_DOMAIN_SUGGESTION_SET
        }
    }
}

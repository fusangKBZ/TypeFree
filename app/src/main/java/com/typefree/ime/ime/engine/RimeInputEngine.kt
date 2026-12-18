package com.typefree.ime.ime.engine

import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.SnippetEntry
import com.typefree.ime.ime.Flypy14Ux
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.NeuralRerankerBridge
import com.typefree.rime.RimeBridge
import com.typefree.rime.RimeSessionClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * [InputEngine] implementation backed by `:rime` ([RimeSessionClient] / [RimeBridge]) supporting:
 * - [InputScheme.RIME_PINYIN] (`rime_ice`, 雾凇全拼整句)
 * - [InputScheme.RIME_DOUBLE_PINYIN_FLYPY] (`double_pinyin_flypy`, 小鹤双拼整句)
 * - [InputScheme.RIME_CUSTOM] (`custom`, 用户导入的 Rime 方案包)
 *
 * Shares [CandidateMerger] with [FlypyInputEngine] so custom snippets (`;sd`, `;yx`, etc.),
 * dynamic date/time/weekday commands (`orq`, `ouj`, `oxq`), `;x` quick symbols (`;q -> ：“`),
 * and `;f` repeat commit behave identically across all input schemes.
 */
class RimeInputEngine(
    val rimeBridge: RimeSessionClient = RimeBridge(),
    initialScheme: InputScheme = InputScheme.RIME_PINYIN,
    var externalEnhancedSchemePredicate: (InputScheme) -> Boolean = { false },
    var customSchemaIdProvider: () -> String = { "rime_ice" },
    val flypy14MixedMatcher: Flypy14MixedInputMatcher = Flypy14MixedInputMatcher(),
    val t9MixedMatcher: T9MixedInputMatcher = T9MixedInputMatcher(),
    val contextReranker: CandidateContextReranker = CandidateContextReranker(),
    var neuralSentenceScorer: NeuralSentenceScorer? = CandidateContextReranker.defaultNeuralScorer(),
    var neuralBeamDecoder: NeuralBeamDecoder? = CandidateContextReranker.defaultNeuralBeamDecoder(),
    var flypy14SlotCharIndex: Flypy14SlotCharIndex = Flypy14SlotCharIndex.shared,
    var neuralAsyncDispatcher: ((Runnable) -> Unit)? = null
) : InputEngine {

    @Volatile internal var flypy14Decoder: Flypy14Decoder? = null
    internal var requestFlypy14Decoder: (() -> Unit)? = null
        set(value) {
            field = value
            if (isFlypy14Mode) value?.invoke()
        }
    internal var neuralAvailable: () -> Boolean = { true }
    internal var neuralModelVersion: () -> Long = { 0L }
    @Volatile internal var validateContextOnWorker: Boolean = false
    var predictNeuralAsyncDispatcher: ((Runnable) -> Unit)? = null
    @Volatile internal var singleFrameFusionWindowMs: Long = SINGLE_FRAME_FUSION_WINDOW_MS
    @Volatile internal var singleFrameFusionSchedulerOverride: Flypy14AdaptiveScheduler? = null
    @Volatile var flypy14InstantEnabled: Boolean = true
    @Volatile var flypy14BeamExpansionEnabled: Boolean = true
    var inputScheme: InputScheme = initialScheme
        private set

    private var normalizedSnippets: List<SnippetEntry> = emptyList()
    private var currentRawCode: String = ""
    private var lastRimeRawPreedit: String = ""
    private var currentMaxCandidates: Int = DEFAULT_PAGE_SIZE
    private data class Flypy14LockedSegment(
        val lockedCode: String,
        val origTokens: String,
        val startIndex: Int,
        val endIndex: Int,
        val lockedSyllable: String
    )

    private data class Flypy14NativeSelectStep(
        val rawCodeAtSelection: String,
        val rimeCandidateIndex: Int,
        val expectedCandidateText: String,
        val expectedInCompPrefixAfter: String
    )

    private var t9PendingCommittedPrefix: String = ""
    private val t9LockedSegments: ArrayDeque<Pair<String, String>> = ArrayDeque()
    private val flypy14LockedSegments: ArrayDeque<Flypy14LockedSegment> = ArrayDeque()
    private val flypy14NativeSelectionHistory: ArrayList<Flypy14NativeSelectStep> = ArrayList()
    private var flypy14NativeSelectionHistoryValid: Boolean = true
    private var flypy14CandidateRimeIndexMap: IntArray = IntArray(0)
    private var t9CandidateRimeIndexMap: IntArray = IntArray(0)
    private var standardCandidateRimeIndexMap: IntArray = IntArray(0)
    private val statePublishLock = Any()
    private val neuralCoordinator = NeuralRefinementCoordinator()
    private val engineInstanceId: Long = nextEngineInstanceId.incrementAndGet()
    private val _flypy14InputRevision = AtomicLong(0L)
    internal val flypy14InputRevision: Long
        get() = _flypy14InputRevision.get()
    @Volatile private var lastExplicitClearRevision: Long = -1L
    @Volatile private var neuralModelGeneration: Long = 0L
    internal var flypy14AdaptiveInference: Flypy14AdaptiveInference = Flypy14AdaptiveInference()
    internal var flypy14AdaptiveSchedulerOverride: Flypy14AdaptiveScheduler? = null

    private data class PendingSilentFrame(
        val generation: Long,
        val scheme: InputScheme,
        val rawCode: String,
        val state: EngineState,
        val indexMap: IntArray,
        val applyIndexMap: (IntArray) -> Unit,
        val onMaterializedLocked: (() -> Unit)? = null
    )

    private var pendingSilentFrame: PendingSilentFrame? = null
    private var silentFrameTimerHandle: Flypy14ScheduledTask? = null
    private var slot0PinnedGeneration: Long = -1L
    private var slot0PinnedRawCode: String = ""

    internal val slot0Pinned: Boolean
        get() = synchronized(statePublishLock) { isSlot0PinnedForCurrentGenLocked() }

    internal val isAwaitingSilentFrame: Boolean
        get() = synchronized(statePublishLock) { pendingSilentFrame != null }

    internal fun effectivePredictNeuralDispatcher(): ((Runnable) -> Unit)? {
        predictNeuralAsyncDispatcher?.let { return it }
        val typing = neuralAsyncDispatcher ?: return null
        return if (typing is ProductionNeuralAsyncDispatcher) {
            sharedPredictNeuralDispatcher
        } else {
            typing
        }
    }

    /**
     * Signals that the UI has painted Frame 1 for [rawCode] with visible [candidates].
     * Once painted, ADR-009 locks visible `slot0` so late L1 neural results never silently
     * swap slot 0 and Space commits visible slot 0 in 0ms.
     */
    fun onUiFrameRendered(rawCode: String, candidates: List<FlypyCandidate>) {
        if (rawCode.isEmpty() || candidates.isEmpty()) return
        synchronized(statePublishLock) {
            if (pendingSilentFrame != null) return
            val cur = _state.value
            if (!cur.isComposing || cur.rawCode != rawCode || cur.candidates.isEmpty()) return
            if (cur.candidates[0].text != candidates[0].text) return
            slot0PinnedGeneration = neuralCoordinator.currentGeneration()
            slot0PinnedRawCode = rawCode
        }
    }

    private fun bumpFlypy14InputRevision(isExplicitClear: Boolean = false): Long {
        val next = _flypy14InputRevision.incrementAndGet()
        lastExplicitClearRevision = if (isExplicitClear) next else -1L
        return next
    }

    private data class AsyncRefinementResult(
        val candidates: List<FlypyCandidate>,
        val indexMap: IntArray,
        val preedit: String? = null,
        val hasMore: Boolean? = null,
        val expandedRimeCandidates: List<com.typefree.rime.RimeCandidate>? = null,
        val expectedBaseFetchedCount: Int? = null,
        val expectedSchemaId: String? = null
    )

    data class NeuralRuntimeDiagnostics(
        val beamSuccessCount: Int = 0,
        val lastBeamLatencyMs: Long = 0L,
        val lastBeamTopText: String = "",
        val lastStatusNote: String = ""
    )

    /**
     * Optional callback invoked when an asynchronous background neural beam/rerank pass
     * updates [state] so IME UI controllers (e.g. [TypingController]) can repaint immediately.
     */
    var onAsyncCandidatesUpdated: (() -> Unit)? = null

    /**
     * Optional lazy self-healing hook invoked on the background neural worker when the native
     * neural reranker or 8105 slot char index is not yet loaded.
     */
    var ensureNeuralReady: (() -> Unit)? = null

    @Volatile
    var neuralDiagnostics: NeuralRuntimeDiagnostics = NeuralRuntimeDiagnostics()
        private set

    private val lazyNeuralRecoveryInFlight = AtomicBoolean(false)

    /**
     * Optional contextual scorer and previous-word chain supplier injected by [TypingController]
     * so in-composition candidate ranking leverages L1/L2 bigram/trigram affinity.
     */
    var contextMatchScorer: ContextMatchScorer? = null
    var contextPrevWordsProvider: (() -> Pair<String?, String?>)? = null

    /**
     * Optional surrounding-text-before-cursor provider (up to 64 chars) injected by [TypingController]
     * so the on-device neural reranker and beam decoder leverage full paragraph context instead of
     * only the last 2 committed words. Disabled automatically in incognito mode.
     */
    var surroundingContextProvider: (() -> String)? = null

    private val isT9Mode: Boolean
        get() = inputScheme == InputScheme.RIME_T9_PINYIN

    private val isFlypy14Mode: Boolean
        get() = inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14

    private val isFlypy26Mode: Boolean
        get() = inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY

    var lastCommittedText: String = ""
        private set

    var isIncognito: Boolean = false
        private set

    var isFixedCandidateOrder: Boolean = false
        private set

    private val _state = MutableStateFlow(EngineState())
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    val isComposing: Boolean
        get() = currentRawCode.isNotEmpty() || t9PendingCommittedPrefix.isNotEmpty()

    init {
        registerActiveEngine(this)
        if (!externalEnhancedSchemePredicate(initialScheme)) {
            applySchemeToBridge(initialScheme)
        }
        NeuralRerankerBridge.setFlypy14Active(
            isFlypy14Mode && !externalEnhancedSchemePredicate(inputScheme)
        )
    }

    fun setInputScheme(scheme: InputScheme) {
        val wasFlypy14 = isFlypy14Mode
        freezeCandidatesInternal(
            clearNeuralPrefix = true,
            materializePendingFrame = false
        )
        if (wasFlypy14 && (scheme != InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 || externalEnhancedSchemePredicate(scheme))) {
            Flypy14Timing.end()
        }
        flypy14Decoder?.reset()
        if (externalEnhancedSchemePredicate(scheme)) {
            inputScheme = scheme
            NeuralRerankerBridge.setFlypy14Active(false)
            resetFlypy14BrowseAndCache()
            val handleToCancel: Flypy14ScheduledTask?
            synchronized(statePublishLock) {
                handleToCancel = clearPendingSilentFrameLocked(resetSlot0Pin = true)
                currentRawCode = ""
                lastRimeRawPreedit = ""
                t9PendingCommittedPrefix = ""
                t9LockedSegments.clear()
                flypy14LockedSegments.clear()
                flypy14NativeSelectionHistory.clear()
                flypy14NativeSelectionHistoryValid = true
                flypy14CandidateRimeIndexMap = IntArray(0)
                t9CandidateRimeIndexMap = IntArray(0)
                standardCandidateRimeIndexMap = IntArray(0)
                lastRimeCandidatesForHistory = emptyList()
                lastInCompPrefixEmpty = true
                lastFlypy14PersonalWords = emptySet()
                _state.value = EngineState()
            }
            handleToCancel?.cancel()
            bumpFlypy14InputRevision()
            return
        }
        if (scheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 && flypy14Decoder == null) {
            requestFlypy14Decoder?.invoke()
        }
        val targetSchema = resolveSchemaId(scheme)
        if (inputScheme == scheme && rimeBridge.activeSchemaId == targetSchema) {
            NeuralRerankerBridge.setFlypy14Active(isFlypy14Mode)
            return
        }
        inputScheme = scheme
        applySchemeToBridge(scheme)
        clearInternal(isExplicitClear = false)
        NeuralRerankerBridge.setFlypy14Active(isFlypy14Mode)
    }

    private fun resolveSchemaId(scheme: InputScheme): String {
        return when (scheme) {
            InputScheme.RIME_T9_PINYIN -> "t9"
            InputScheme.RIME_DOUBLE_PINYIN_FLYPY -> "double_pinyin_flypy"
            InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 -> "double_pinyin_flypy_14"
            InputScheme.RIME_PINYIN -> "rime_ice"
        }
    }

    private fun applySchemeToBridge(scheme: InputScheme) {
        val targetSchema = resolveSchemaId(scheme)
        rimeBridge.selectSchema(targetSchema)
        applySessionOptions()
    }

    private fun applySessionOptions() {
        rimeBridge.setOption("_incognito", isIncognito)
        rimeBridge.setOption("enable_user_dict", !isIncognito)
        rimeBridge.setOption("fixed_candidate_order", isFixedCandidateOrder)
    }

    override fun updateSnippets(snippets: List<SnippetEntry>, nowMillis: Long) {
        normalizedSnippets = CandidateMerger.normalizeSnippets(snippets)
        if (currentRawCode.isNotEmpty()) {
            syncState(nowMillis)
        }
    }

    override fun recordExternalCommit(text: String) {
        if (text.isNotBlank()) {
            lastExplicitClearRevision = -1L
            if (isComposing) freezeCandidates()
            lastCommittedText = text
            contextReranker.domainHeatTracker.recordCommittedWord(text, isIncognito)
        }
    }

    /** Invalidates any in-flight async neural task when surrounding editor context changes externally. */
    fun onContextChanged() {
        lastExplicitClearRevision = -1L
        freezeCandidatesInternal(clearNeuralPrefix = true, materializePendingFrame = false)
        if (isFlypy14Mode) {
            Flypy14Timing.end()
        }
    }

    /** Invalidates any in-flight async neural task when the native neural model is loaded, switched, or unloaded. */
    fun onNeuralModelStateChanged() {
        lastExplicitClearRevision = -1L
        neuralModelGeneration++
        flypy14AdaptiveInference.resetAll()
        freezeCandidates()
    }

    @Volatile internal var selectionHistory: SelectionHistory? = null
    internal var allowPersonalization: () -> Boolean = { true }
    private var fetchedCount = 0
    private var lastRimeCandidatesForHistory: List<com.typefree.rime.RimeCandidate> = emptyList()
    private var lastInCompPrefixEmpty: Boolean = true
    private var lastFlypy14PersonalWords: Set<String> = emptySet()

    private fun historyKey(): String? {
        val maxLen = if (isFlypy14Mode) MAX_RIME_INPUT_LENGTH else 24
        if (isFixedCandidateOrder || isIncognito || !allowPersonalization() ||
            currentRawCode.length !in 2..maxLen ||
            currentRawCode.startsWith(";") || currentRawCode.startsWith("/") ||
            t9PendingCommittedPrefix.isNotEmpty() ||
            (isFlypy14Mode && (flypy14LockedSegments.isNotEmpty() || syllableBrowse != null))
        ) return null
        return inputScheme.name + ":" + currentRawCode
    }

    private fun flypy14PairwiseKey(rawCode: String = currentRawCode): String? {
        if (!isFlypy14Mode || isFixedCandidateOrder || isIncognito || !allowPersonalization() ||
            flypy14LockedSegments.isNotEmpty() || syllableBrowse != null ||
            t9PendingCommittedPrefix.isNotEmpty() ||
            rawCode.length !in 2..MAX_RIME_INPUT_LENGTH ||
            rawCode.startsWith(";") || rawCode.startsWith("/")
        ) return null
        val expectedSyls = expectedFlypySyllableCount(rawCode, is14Key = true)
        if (expectedSyls !in 1..SelectionHistory.MAX_WORD_LENGTH) return null
        return InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14.name + ":" + rawCode
    }

    private fun hasFlypy14PairwiseEvidence(
        history: SelectionHistory?,
        pairwiseKey: String?,
        context: String?
    ): Boolean {
        if (history == null || pairwiseKey.isNullOrEmpty()) return false
        return !history.pairwiseBackoffBuckets(pairwiseKey, context).isEmpty
    }

    private fun expectedFlypySyllableCount(rawCode: String, is14Key: Boolean): Int {
        if (rawCode.isEmpty()) return -1
        val first = rawCode[0]
        if (first == ';' || first == '/' || first == '\'' || rawCode[rawCode.lastIndex] == '\'') return -1
        var segLen = 0
        var totalLen = 0
        for (i in rawCode.indices) {
            val ch = rawCode[i]
            if (ch == '\'') {
                if (segLen == 0 || (segLen and 1) != 0) return -1
                segLen = 0
                continue
            }
            val valid = if (is14Key) Flypy14KeyHelper.isFlypy14InputChar(ch) else ch in 'a'..'z'
            if (!valid) return -1
            segLen++
            totalLen++
        }
        if (segLen == 0 || (segLen and 1) != 0) return -1
        return totalLen / 2
    }

    private fun isNativeCandidateFullCoverage(
        candidate: com.typefree.rime.RimeCandidate,
        rawCode: String,
        expectedFlypySyls: Int
    ): Boolean = Flypy14PairwiseRanker.isNativeFullCoverageCandidate(candidate, rawCode, expectedFlypySyls)

    private fun canLearnSelection(
        rawCode: String,
        word: String,
        rawIndex: Int,
        rimeMeta: List<com.typefree.rime.RimeCandidate>
    ): Boolean {
        if (!LocalHanziPinyinConverter.isPureHanzi(word)) return false
        val wordLen = LocalHanziPinyinConverter.hanziLength(word)
        if (!isFlypy14Mode) {
            return rawIndex >= 0 && wordLen <= 4
        }
        if (wordLen !in 1..SelectionHistory.MAX_WORD_LENGTH) return false
        val expectedFlypySyls = expectedFlypySyllableCount(rawCode, is14Key = true)
        if (expectedFlypySyls <= 0 || wordLen != expectedFlypySyls) return false
        if (rawIndex >= 0) {
            val meta = rimeMeta.getOrNull(rawIndex) ?: return false
            if (meta.text != word) return false
            if (!isNativeCandidateFullCoverage(meta, rawCode, expectedFlypySyls)) return false
        }
        return true
    }

    private fun mergeFlypy14PersonalCandidates(
        ranked: List<CandidateContextReranker.IndexedCandidate>,
        personalWords: List<String>,
        rimeMeta: List<com.typefree.rime.RimeCandidate>,
        rawCode: String,
        expectedSyllables: Int
    ): List<CandidateContextReranker.IndexedCandidate> {
        if (personalWords.isEmpty()) return ranked
        val personalSet = personalWords.toHashSet()
        val fullCoverageNativeIdx = HashMap<String, Int>(personalWords.size)
        for (i in rimeMeta.indices) {
            val rc = rimeMeta[i]
            if (rc.text in personalSet &&
                !fullCoverageNativeIdx.containsKey(rc.text) &&
                isNativeCandidateFullCoverage(rc, rawCode, expectedSyllables)
            ) {
                fullCoverageNativeIdx[rc.text] = i
            }
        }

        val out = ArrayList<CandidateContextReranker.IndexedCandidate>(ranked.size + personalWords.size)
        val seen = HashSet<String>(ranked.size + personalWords.size)
        for (item in ranked) {
            if (!seen.add(item.candidate.text)) continue
            val text = item.candidate.text
            if (text in personalSet) {
                val nativeIdx = fullCoverageNativeIdx[text]
                val resolvedIdx = when {
                    nativeIdx != null -> nativeIdx
                    item.originalRimeIndex >= 0 &&
                        rimeMeta.getOrNull(item.originalRimeIndex)?.let {
                            it.text == text && isNativeCandidateFullCoverage(it, rawCode, expectedSyllables)
                        } == true -> item.originalRimeIndex
                    else -> -1
                }
                out.add(item.copy(originalRimeIndex = resolvedIdx))
            } else {
                out.add(item)
            }
        }

        var nextBoostSlot = minOf(PERSONAL_LEXICON_FIRST_SLOT, out.size)
        var boostedCount = 0
        for ((pIdx, word) in personalWords.withIndex()) {
            val existingPos = out.indexOfFirst { it.candidate.text == word }
            if (existingPos >= 0) {
                if (existingPos < PERSONAL_LEXICON_TOP_WINDOW) {
                    if (existingPos >= nextBoostSlot) {
                        nextBoostSlot = minOf(existingPos + 1, PERSONAL_LEXICON_TOP_WINDOW - 1)
                    }
                    continue
                }
                if (boostedCount < MAX_BOOSTED_PERSONAL_CANDIDATES) {
                    val moved = out.removeAt(existingPos)
                    val target = minOf(nextBoostSlot, out.size, PERSONAL_LEXICON_TOP_WINDOW - 1)
                    out.add(target, moved)
                    nextBoostSlot = minOf(target + 1, PERSONAL_LEXICON_TOP_WINDOW - 1)
                    boostedCount++
                }
                continue
            }

            val resolvedIdx = fullCoverageNativeIdx[word] ?: -1
            val entry = CandidateContextReranker.IndexedCandidate(
                candidate = FlypyCandidate(text = word, codeHint = ""),
                originalRimeIndex = resolvedIdx
            )
            if (pIdx == 0 || boostedCount < MAX_BOOSTED_PERSONAL_CANDIDATES) {
                val target = minOf(nextBoostSlot, out.size, PERSONAL_LEXICON_TOP_WINDOW - 1)
                out.add(target, entry)
                nextBoostSlot = minOf(target + 1, PERSONAL_LEXICON_TOP_WINDOW - 1)
                boostedCount++
            } else {
                val tailSlot = minOf(PERSONAL_LEXICON_TOP_WINDOW, out.size)
                out.add(tailSlot, entry)
            }
        }
        return out
    }

    private fun promotePick(
        ranked: List<CandidateContextReranker.IndexedCandidate>,
        pick: SelectionHistory.Pick?,
        rawCode: String,
        rimeMeta: List<com.typefree.rime.RimeCandidate>,
        allowOffPageRecall: Boolean = true
    ): List<CandidateContextReranker.IndexedCandidate> {
        if (pick == null) return ranked
        if (!isFlypy14Mode) {
            if (ranked.isEmpty() || ranked.first().candidate.text.length > 4) return ranked
            val index = ranked.indexOfFirst { it.originalRimeIndex >= 0 && it.candidate.text == pick.word }
            val destination = when {
                // Preserve context corrections and long phrase anchors over a generic preference.
                pick.strength >= 2.6 && ranked.first().originalRimeIndex == 0 &&
                    ranked.first().candidate.text.length <= pick.word.length -> 0
                pick.strength >= 1.5 -> 1
                pick.strength >= 0.8 -> 2
                else -> 3
            }
            if (index <= destination) return ranked
            return ranked.toMutableList().apply { add(destination, removeAt(index)) }
        }

        if (!LocalHanziPinyinConverter.isPureHanzi(pick.word)) return ranked
        val pickLen = LocalHanziPinyinConverter.hanziLength(pick.word)
        if (pickLen !in 1..SelectionHistory.MAX_WORD_LENGTH) return ranked

        val expectedFlypySyls = expectedFlypySyllableCount(rawCode, is14Key = true)
        if (expectedFlypySyls <= 0 || pickLen != expectedFlypySyls) return ranked

        val leadText = ranked.firstOrNull()?.candidate?.text
        val leadLen = if (leadText != null && LocalHanziPinyinConverter.isPureHanzi(leadText)) {
            LocalHanziPinyinConverter.hanziLength(leadText)
        } else {
            0
        }
        if (pickLen <= 4 && leadLen > 4) return ranked

        val index = ranked.indexOfFirst { item ->
            item.candidate.text == pick.word && when {
                item.originalRimeIndex >= 0 -> {
                    val meta = rimeMeta.getOrNull(item.originalRimeIndex)
                    meta != null && meta.text == item.candidate.text &&
                        isNativeCandidateFullCoverage(meta, rawCode, expectedFlypySyls)
                }
                else -> true
            }
        }
        val destination = when {
            // Preserve context corrections and long phrase anchors over a generic preference.
            pick.strength >= 2.6 &&
                (ranked.isEmpty() || (ranked.first().originalRimeIndex == 0 && leadLen <= pickLen)) -> 0
            pick.strength >= 1.5 -> 1
            pick.strength >= 0.8 -> 2
            else -> 3
        }
        if (index >= 0) {
            if (index <= destination) return ranked
            return ranked.toMutableList().apply { add(destination.coerceAtMost(size - 1), removeAt(index)) }
        }

        if (!allowOffPageRecall) return ranked
        if (pickLen !in LONG_PHRASE_RECALL_MIN_LENGTH..SelectionHistory.MAX_WORD_LENGTH) return ranked
        if (pick.strength < LONG_PHRASE_OFF_PAGE_MIN_STRENGTH) return ranked
        if (ranked.any { it.candidate.text == pick.word }) return ranked

        val hasConflictingFullLength = rimeMeta.any { rc ->
            rc.isFullCoverage &&
                LocalHanziPinyinConverter.isPureHanzi(rc.text) &&
                LocalHanziPinyinConverter.hanziLength(rc.text) != pickLen
        }
        if (hasConflictingFullLength) return ranked

        val nativeIdx = rimeMeta.indexOfFirst { rc ->
            rc.text == pick.word && isNativeCandidateFullCoverage(rc, rawCode, expectedFlypySyls)
        }.takeIf { it >= 0 } ?: -1

        val recalled = CandidateContextReranker.IndexedCandidate(
            candidate = FlypyCandidate(text = pick.word, codeHint = ""),
            originalRimeIndex = nativeIdx
        )
        val insertAt = destination.coerceIn(0, ranked.size)
        return ranked.toMutableList().apply { add(insertAt, recalled) }
    }

    private fun indexMap() = when {
        isFlypy14Mode -> flypy14CandidateRimeIndexMap
        isT9Mode -> t9CandidateRimeIndexMap
        else -> standardCandidateRimeIndexMap
    }

    private fun snippetsForCode(code: String): List<SnippetEntry> {
        if (normalizedSnippets.isEmpty() || code.isEmpty()) return emptyList()
        if (code.startsWith(";") && code.length >= 3) {
            val body = code.substring(1)
            if (body.all { it in 'a'..'z' }) {
                val out = ArrayList<SnippetEntry>(normalizedSnippets.size * 2)
                out.addAll(normalizedSnippets)
                for (entry in normalizedSnippets) {
                    if (entry.flypyCode.startsWith("/")) {
                        out.add(entry.copy(flypyCode = ";" + entry.flypyCode.substring(1)))
                    }
                }
                return out
            }
        }
        return normalizedSnippets
    }

    private fun isSlot0PinnedForLocked(gen: Long, rawCode: String): Boolean {
        return slot0PinnedGeneration == gen &&
            slot0PinnedRawCode == rawCode &&
            _state.value.candidates.isNotEmpty()
    }

    private fun isSlot0PinnedForCurrentGenLocked(): Boolean {
        val currentGen = neuralCoordinator.currentGeneration()
        val raw = _state.value.rawCode
        return raw.isNotEmpty() && isSlot0PinnedForLocked(currentGen, raw)
    }

    private fun clearPendingSilentFrameLocked(resetSlot0Pin: Boolean = false): Flypy14ScheduledTask? {
        val handle = silentFrameTimerHandle
        silentFrameTimerHandle = null
        pendingSilentFrame = null
        if (resetSlot0Pin) {
            slot0PinnedGeneration = -1L
            slot0PinnedRawCode = ""
        }
        return handle
    }

    private fun materializePendingSilentFrameIfAny(pinSlot0: Boolean = false): Boolean {
        val handleToCancel: Flypy14ScheduledTask?
        var materialized = false
        synchronized(statePublishLock) {
            val frame = pendingSilentFrame
            if (frame != null &&
                frame.generation == neuralCoordinator.currentGeneration() &&
                frame.scheme == inputScheme &&
                frame.rawCode == currentRawCode
            ) {
                handleToCancel = silentFrameTimerHandle
                silentFrameTimerHandle = null
                pendingSilentFrame = null
                frame.applyIndexMap(frame.indexMap)
                frame.onMaterializedLocked?.invoke()
                _state.value = frame.state
                if (pinSlot0 && frame.state.candidates.isNotEmpty()) {
                    slot0PinnedGeneration = frame.generation
                    slot0PinnedRawCode = frame.rawCode
                }
                materialized = true
            } else {
                handleToCancel = null
            }
        }
        handleToCancel?.cancel()
        return materialized
    }

    private fun flushPendingSilentFrameIfCurrent(gen: Long) {
        val handleToCancel: Flypy14ScheduledTask?
        var published = false
        synchronized(statePublishLock) {
            val frame = pendingSilentFrame
            if (frame != null &&
                frame.generation == gen &&
                neuralCoordinator.isCurrent(gen) &&
                frame.scheme == inputScheme &&
                frame.rawCode == currentRawCode
            ) {
                handleToCancel = silentFrameTimerHandle
                silentFrameTimerHandle = null
                pendingSilentFrame = null
                frame.applyIndexMap(frame.indexMap)
                frame.onMaterializedLocked?.invoke()
                _state.value = frame.state
                if (frame.state.candidates.isNotEmpty()) {
                    slot0PinnedGeneration = gen
                    slot0PinnedRawCode = frame.rawCode
                }
                published = true
            } else {
                handleToCancel = null
            }
        }
        handleToCancel?.cancel()
        if (published) {
            onAsyncCandidatesUpdated?.invoke()
        }
    }

    private fun resolveSingleFrameScheduler(dispatcher: ((Runnable) -> Unit)?): Flypy14AdaptiveScheduler? {
        singleFrameFusionSchedulerOverride?.let { return it }
        return (dispatcher as? ProductionNeuralAsyncDispatcher)?.adaptiveScheduler
    }

    private fun installPendingSilentFrameLocked(
        frame: PendingSilentFrame,
        onBeforeBufferLocked: (() -> Unit)? = null
    ): Flypy14ScheduledTask? {
        val prevHandle = clearPendingSilentFrameLocked(resetSlot0Pin = true)
        pendingSilentFrame = frame
        onBeforeBufferLocked?.invoke()
        val cur = _state.value
        if (!cur.isComposing) {
            _state.value = frame.state.copy(candidates = emptyList())
        }
        return prevHandle
    }

    private fun armSilentFrameTimerIfPending(gen: Long, scheduler: Flypy14AdaptiveScheduler) {
        val windowMs = singleFrameFusionWindowMs
        if (windowMs <= 0L) {
            flushPendingSilentFrameIfCurrent(gen)
            return
        }
        val stillPending = synchronized(statePublishLock) {
            pendingSilentFrame?.generation == gen && neuralCoordinator.isCurrent(gen)
        }
        if (!stillPending) return
        val handle = try {
            scheduler.schedule(windowMs) {
                flushPendingSilentFrameIfCurrent(gen)
            }
        } catch (_: Throwable) {
            flushPendingSilentFrameIfCurrent(gen)
            return
        }
        var cancelReturned = false
        synchronized(statePublishLock) {
            if (pendingSilentFrame?.generation == gen && neuralCoordinator.isCurrent(gen)) {
                silentFrameTimerHandle = handle
            } else {
                cancelReturned = true
            }
        }
        if (cancelReturned) {
            handle.cancel()
        }
    }

    private fun mergeKeepingPinnedSlot0(
        currentCandidates: List<FlypyCandidate>,
        currentIndexMap: IntArray,
        updatedCandidates: List<FlypyCandidate>,
        updatedIndexMap: IntArray
    ): Pair<List<FlypyCandidate>, IntArray> {
        if (currentCandidates.isEmpty()) {
            return updatedCandidates to updatedIndexMap
        }
        val pinnedCandidate = currentCandidates[0]
        val pinnedText = pinnedCandidate.text
        val pinnedRimeIdx = currentIndexMap.getOrNull(0) ?: -1
        val outCandidates = ArrayList<FlypyCandidate>(updatedCandidates.size + 1)
        val outIndices = ArrayList<Int>(updatedCandidates.size + 1)
        outCandidates.add(pinnedCandidate)
        outIndices.add(pinnedRimeIdx)
        val seen = HashSet<String>(updatedCandidates.size + 2)
        seen.add(pinnedText)
        for (i in updatedCandidates.indices) {
            val cand = updatedCandidates[i]
            if (seen.add(cand.text)) {
                outCandidates.add(cand)
                outIndices.add(updatedIndexMap.getOrNull(i) ?: -1)
            }
        }
        return outCandidates to outIndices.toIntArray()
    }

    fun freezeCandidates() {
        freezeCandidatesInternal(clearNeuralPrefix = false, materializePendingFrame = true)
    }

    private fun freezeCandidatesInternal(
        clearNeuralPrefix: Boolean = false,
        materializePendingFrame: Boolean = true
    ) {
        flypy14AdaptiveInference.resetKeystrokeCadence()
        val handleToCancel: Flypy14ScheduledTask?
        synchronized(statePublishLock) {
            val pending = pendingSilentFrame
            if (materializePendingFrame &&
                pending != null &&
                pending.generation == neuralCoordinator.currentGeneration() &&
                pending.scheme == inputScheme &&
                pending.rawCode == currentRawCode
            ) {
                pending.applyIndexMap(pending.indexMap)
                pending.onMaterializedLocked?.invoke()
                _state.value = pending.state
                if (pending.state.candidates.isNotEmpty()) {
                    slot0PinnedGeneration = pending.generation
                    slot0PinnedRawCode = pending.rawCode
                }
            }
            handleToCancel = clearPendingSilentFrameLocked(resetSlot0Pin = !materializePendingFrame)
            neuralCoordinator.invalidate()
            if (isFlypy14Mode && currentRawCode.isNotEmpty()) {
                flypy14ReadingOrderFrozen = true
                if (flypy14FrozenOptions == null && _state.value.t9Syllables.isNotEmpty()) {
                    flypy14FrozenOptions = _state.value.t9Syllables
                }
            }
        }
        handleToCancel?.cancel()
        NeuralRerankerBridge.cancelPending(clearPrefix = clearNeuralPrefix)
    }

    override fun requestMoreCandidates(minCount: Int) {
        freezeCandidates()
        val old = _state.value
        if (currentRawCode.isEmpty()) {
            currentMaxCandidates = maxOf(currentMaxCandidates, minCount)
            rimeBridge.pageSize = currentMaxCandidates
            return
        }
        if (!old.hasMore || currentRawCode.startsWith(";")) return
        val target = maxOf(minCount, if (currentMaxCandidates < 60) 60 else currentMaxCandidates + 60)
        val ctx = rimeBridge.getContext(target)
        // A busy bridge returns an empty snapshot. Keep the existing list and retry on next scroll.
        if (ctx.candidates.size < fetchedCount || ctx.candidates.isEmpty()) return
        val seen = old.candidates.mapTo(hashSetOf()) { it.text }
        val append = ArrayList<FlypyCandidate>()
        val indices = ArrayList<Int>()
        for (n in fetchedCount until ctx.candidates.size) {
            val entry = ctx.candidates[n]
            if (!seen.add(entry.text)) continue
            append.add(FlypyCandidate(entry.text, if (isFlypy14Mode || isT9Mode) "" else entry.comment))
            indices.add(n)
        }
        currentMaxCandidates = target
        fetchedCount = ctx.candidates.size
        lastRimeCandidatesForHistory = ctx.candidates
        synchronized(statePublishLock) {
            val updated = indexMap() + indices.toIntArray()
            val updatedCandidates = old.candidates + append
            when {
                isFlypy14Mode -> flypy14CandidateRimeIndexMap = updated
                isT9Mode -> t9CandidateRimeIndexMap = updated
                else -> standardCandidateRimeIndexMap = updated
            }
            val nextState = old.copy(candidates = updatedCandidates, hasMore = ctx.hasMore)
            _state.value = nextState
            if (isFlypy14Mode && syllableBrowse == null && nextState.t9Syllables.isNotEmpty()) {
                refreshFlypy14BrowseCacheLocked(
                    baseCode = currentRawCode,
                    lockCount = flypy14LockedSegments.size,
                    options = flypy14FrozenOptions ?: nextState.t9Syllables,
                    active = "",
                    candidates = updatedCandidates,
                    indexMap = updated,
                    rimeMeta = ctx.candidates,
                    mixedPreedit = nextState.preedit,
                    mixedHasMore = ctx.hasMore
                )
            }
        }
    }

    override fun setIncognitoMode(incognito: Boolean) {
        val changed = isIncognito != incognito
        lastExplicitClearRevision = -1L
        freezeCandidatesInternal(clearNeuralPrefix = true, materializePendingFrame = false)
        if (isFlypy14Mode) {
            Flypy14Timing.end()
        }
        resetFlypy14BrowseAndCache()
        flypy14Decoder?.reset()
        flypy14NativeSelectionHistory.clear()
        flypy14NativeSelectionHistoryValid = true
        selectionHistory?.cancelUndo()
        isIncognito = incognito
        if (incognito) {
            contextReranker.domainHeatTracker.reset()
        }
        if (changed) {
            bumpFlypy14InputRevision()
        }
        if (externalEnhancedSchemePredicate(inputScheme)) return
        rimeBridge.setOption("_incognito", incognito)
        rimeBridge.setOption("enable_user_dict", !incognito)
        if (currentRawCode.isNotEmpty()) {
            syncState()
        }
    }

    override fun setFixedCandidateOrder(fixedOrder: Boolean?) {
        freezeCandidatesInternal(clearNeuralPrefix = false, materializePendingFrame = false)
        if (isFlypy14Mode) {
            Flypy14Timing.end()
        }
        resetFlypy14BrowseAndCache()
        val resolved = fixedOrder ?: false
        val changed = isFixedCandidateOrder != resolved
        selectionHistory?.cancelUndo()
        if (resolved) flypy14Decoder?.reset()
        isFixedCandidateOrder = resolved
        if (changed) {
            bumpFlypy14InputRevision()
        }
        if (externalEnhancedSchemePredicate(inputScheme)) return
        rimeBridge.setOption("fixed_candidate_order", resolved)
        if (currentRawCode.isNotEmpty()) {
            syncState()
        }
    }

    override fun onKey(key: KeyInput): EngineResult {
        val keyStartNs = System.nanoTime()
        val wasSyllableBrowsing = syllableBrowse != null
        val hadActiveFlypy14Browse = isFlypy14Mode && Flypy14Ux.BROWSE &&
            syllableBrowse?.selected?.isNotEmpty() == true
        if (key is KeyInput.CharKey && hadActiveFlypy14Browse &&
            (Flypy14KeyHelper.isFlypy14InputChar(key.char) || (key.char == '\'' && currentRawCode.isNotEmpty())) &&
            (currentRawCode.length >= MAX_RIME_INPUT_LENGTH || (key.char == '\'' && currentRawCode.endsWith('\'')))
        ) {
            confirmFlypy14Browse()
            selectionHistory?.cancelUndo()
            return EngineResult.Consumed
        }
        resetFlypy14BrowseAndCache()
        if (key !is KeyInput.Backspace) selectionHistory?.cancelUndo()
        return when (key) {
            is KeyInput.CharKey -> onCharInput(key.char, key.nowMillis, keyStartNs)
            is KeyInput.Backspace -> onBackspace(key.nowMillis)
            KeyInput.Space -> onSpace(wasSyllableBrowsing)
            KeyInput.Enter -> onEnter()
            is KeyInput.CommaOrPeriod -> onCommaOrPeriod(key.isComma, key.commaPeriodQuickSelect)
        }
    }

    override fun select(index: Int): EngineResult {
        materializePendingSilentFrameIfAny()
        val wasSyllableBrowsing = syllableBrowse != null
        val wasFlypy14Locked = isFlypy14Mode && flypy14LockedSegments.isNotEmpty()
        val rawCodeBeforeCommit = currentRawCode
        val key = if (wasSyllableBrowsing || wasFlypy14Locked) null else historyKey()
        val pairwiseKey = if (wasSyllableBrowsing || wasFlypy14Locked) null else flypy14PairwiseKey(rawCodeBeforeCommit)
        val contextBeforeCommit = if ((key != null || pairwiseKey != null) && isFlypy14Mode) {
            resolveSurroundingContext()
        } else {
            null
        }
        val rimeMetaBeforeCommit = lastRimeCandidatesForHistory
        val inCompPrefixEmptyBeforeCommit = lastInCompPrefixEmpty
        val personalWordsBeforeCommit = lastFlypy14PersonalWords
        val candidatesBeforeCommit: List<FlypyCandidate>
        val indexMapBeforeCommit: IntArray
        synchronized(statePublishLock) {
            candidatesBeforeCommit = _state.value.candidates
            indexMapBeforeCommit = indexMap()
        }
        val rawIndex = indexMapBeforeCommit.getOrNull(index) ?: -1
        val text = candidatesBeforeCommit.getOrNull(index)?.text
        resetFlypy14BrowseAndCache()
        freezeCandidates()
        val result = commitCandidate(index)
        if (result is EngineResult.Commit && isFlypy14Mode) {
            Flypy14Timing.commit(candidatesBeforeCommit, index)
        }
        if (result is EngineResult.Commit && result.text == text && (key != null || pairwiseKey != null)) {
            if (inCompPrefixEmptyBeforeCommit &&
                (rawIndex >= 0 || isFlypy14Mode) &&
                canLearnSelection(
                    rawCode = rawCodeBeforeCommit,
                    word = result.text,
                    rawIndex = rawIndex,
                    rimeMeta = rimeMetaBeforeCommit
                )
            ) {
                val effectiveRank = if (rawIndex >= 0) rawIndex else index
                if (isFlypy14Mode && pairwiseKey != null) {
                    val expectedSyls = expectedFlypySyllableCount(rawCodeBeforeCommit, is14Key = true)
                    val losers = Flypy14PairwiseRanker.collectLosersForSelection(
                        candidates = candidatesBeforeCommit,
                        indices = indexMapBeforeCommit,
                        rimeMeta = rimeMetaBeforeCommit,
                        rawCode = rawCodeBeforeCommit,
                        expectedSyllables = expectedSyls,
                        selectedIndex = index,
                        selectedWord = result.text
                    )
                    val isPersonalWord = result.text in personalWordsBeforeCommit ||
                        result.text in Flypy14PersonalLexicon.shared.lookup(rawCodeBeforeCommit)
                    selectionHistory?.recordFlypy14Selection(
                        key = pairwiseKey,
                        word = result.text,
                        rank = effectiveRank,
                        context = contextBeforeCommit,
                        recordPick = key != null,
                        losers = losers,
                        displayedRank = index,
                        explicitBehindPick = index > 0,
                        isPersonalWord = isPersonalWord
                    )
                } else if (key != null) {
                    selectionHistory?.record(
                        key,
                        result.text,
                        effectiveRank,
                        contextBeforeCommit
                    )
                }
            }
        }
        return result
    }

    private fun commitCandidate(index: Int): EngineResult {
        val cands: List<FlypyCandidate>
        val rimeIdxSnapshot: Int
        synchronized(statePublishLock) {
            cands = _state.value.candidates
            rimeIdxSnapshot = when {
                isFlypy14Mode -> flypy14CandidateRimeIndexMap.getOrNull(index) ?: -1
                isT9Mode -> t9CandidateRimeIndexMap.getOrNull(index) ?: -1
                else -> if (index < standardCandidateRimeIndexMap.size) {
                    standardCandidateRimeIndexMap[index]
                } else {
                    val prefixCount = CandidateMerger.exactSnippetsForCode(
                        currentRawCode,
                        snippetsForCode(currentRawCode)
                    ).size + CandidateMerger.dynamicCommandCandidates(currentRawCode).size
                    index - prefixCount
                }
            }
        }
        val picked = cands.getOrNull(index) ?: return EngineResult.Consumed
        if (isFlypy14Mode) {
            if (!currentRawCode.startsWith(";")) {
                val rimeIdx = rimeIdxSnapshot
                if (rimeIdx >= 0) {
                    val rawCodeBeforeSelect = currentRawCode
                    val expectedCandText = lastRimeCandidatesForHistory.getOrNull(rimeIdx)?.text ?: picked.text
                    val committed = rimeBridge.selectCandidate(rimeIdx)
                    val afterCtx = rimeBridge.getContext(currentMaxCandidates)
                    if (committed == null && afterCtx.rawInput.isNotEmpty() && afterCtx.candidates.isNotEmpty()) {
                        val (afterPrefix, _) = T9PinyinHelper.splitRimePreedit(afterCtx.preedit)
                        if (afterPrefix.isNotEmpty() && rawCodeBeforeSelect.isNotEmpty() && flypy14NativeSelectionHistoryValid) {
                            val prevRaw = flypy14NativeSelectionHistory.lastOrNull()?.rawCodeAtSelection.orEmpty()
                            if (rawCodeBeforeSelect.startsWith(prevRaw)) {
                                flypy14NativeSelectionHistory.add(
                                    Flypy14NativeSelectStep(
                                        rawCodeAtSelection = rawCodeBeforeSelect,
                                        rimeCandidateIndex = rimeIdx,
                                        expectedCandidateText = expectedCandText,
                                        expectedInCompPrefixAfter = afterPrefix
                                    )
                                )
                            } else {
                                flypy14NativeSelectionHistoryValid = false
                            }
                        } else if (afterPrefix.isNotEmpty()) {
                            flypy14NativeSelectionHistoryValid = false
                        }
                        flypy14LockedSegments.clear()
                        currentRawCode = afterCtx.rawInput
                        syncState()
                        bumpFlypy14InputRevision()
                        return EngineResult.Consumed
                    }
                    val finalOut = t9PendingCommittedPrefix + (committed?.takeIf { it.isNotEmpty() } ?: picked.text)
                    contextReranker.domainHeatTracker.recordCommittedWord(finalOut, isIncognito)
                    clearInternal(isExplicitClear = false)
                    lastCommittedText = finalOut
                    return EngineResult.Commit(finalOut, remainComposing = false)
                } else if (
                    flypy14LockedSegments.size >= 2 &&
                    picked.text.codePointCount(0, picked.text.length) == 1 &&
                    LocalHanziPinyinConverter.isPureHanzi(picked.text)
                ) {
                    val firstSeg = flypy14LockedSegments.first()
                    if (firstSeg.startIndex == 0 && firstSeg.endIndex in 1..currentRawCode.length) {
                        val dropEnd = if (firstSeg.endIndex < currentRawCode.length && currentRawCode[firstSeg.endIndex] == '\'') {
                            firstSeg.endIndex + 1
                        } else {
                            firstSeg.endIndex
                        }
                        val remainder = currentRawCode.substring(dropEnd)
                        if (remainder.isNotEmpty()) {
                            flypy14LockedSegments.removeFirst()
                            val shifted = ArrayDeque<Flypy14LockedSegment>(flypy14LockedSegments.size)
                            for (seg in flypy14LockedSegments) {
                                shifted.addLast(
                                    seg.copy(
                                        startIndex = (seg.startIndex - dropEnd).coerceAtLeast(0),
                                        endIndex = (seg.endIndex - dropEnd).coerceAtLeast(0)
                                    )
                                )
                            }
                            flypy14LockedSegments.clear()
                            flypy14LockedSegments.addAll(shifted)
                            t9PendingCommittedPrefix += picked.text
                            currentRawCode = remainder
                            rimeBridge.clearComposition()
                            rimeBridge.processKeyText(remainder)
                            syncState()
                            bumpFlypy14InputRevision()
                            return EngineResult.Consumed
                        }
                    }
                }
            }
            val finalOut = t9PendingCommittedPrefix + picked.text
            if (!currentRawCode.startsWith(";")) {
                if (picked.text.any { it in 'a'..'z' || it in 'A'..'Z' }) {
                    flypy14MixedMatcher.recordWordSelected(picked.text, isIncognito)
                }
                contextReranker.domainHeatTracker.recordCommittedWord(finalOut, isIncognito)
            }
            clearInternal(isExplicitClear = false)
            lastCommittedText = finalOut
            return EngineResult.Commit(finalOut, remainComposing = false)
        }
        if (isT9Mode) {
            val rimeIdx = rimeIdxSnapshot
            if (rimeIdx >= 0) {
                val committed = rimeBridge.selectCandidate(rimeIdx)
                val afterCtx = rimeBridge.getContext(currentMaxCandidates)
                if (committed == null && afterCtx.rawInput.isNotEmpty() && afterCtx.candidates.isNotEmpty()) {
                    currentRawCode = afterCtx.rawInput
                    syncState()
                    bumpFlypy14InputRevision()
                    return EngineResult.Consumed
                }
                val finalOut = t9PendingCommittedPrefix + (committed?.takeIf { it.isNotEmpty() } ?: picked.text)
                contextReranker.domainHeatTracker.recordCommittedWord(finalOut, isIncognito)
                clearInternal(isExplicitClear = false)
                lastCommittedText = finalOut
                return EngineResult.Commit(finalOut, remainComposing = false)
            }
            val finalOut = t9PendingCommittedPrefix + picked.text
            t9MixedMatcher.recordWordSelected(picked.text, isIncognito)
            contextReranker.domainHeatTracker.recordCommittedWord(finalOut, isIncognito)
            clearInternal(isExplicitClear = false)
            lastCommittedText = finalOut
            return EngineResult.Commit(finalOut, remainComposing = false)
        }
        if (!currentRawCode.startsWith(";")) {
            val rimeIdx = rimeIdxSnapshot
            if (rimeIdx >= 0) {
                val committed = rimeBridge.selectCandidate(rimeIdx)
                val afterCtx = rimeBridge.getContext(currentMaxCandidates)
                if (committed == null && afterCtx.rawInput.isNotEmpty() && afterCtx.candidates.isNotEmpty()) {
                    // Partial segment selection in multi-syllable composition: stay composing remaining syllables
                    currentRawCode = afterCtx.rawInput
                    syncState()
                    bumpFlypy14InputRevision()
                    return EngineResult.Consumed
                }
                val finalOut = t9PendingCommittedPrefix + (committed?.takeIf { it.isNotEmpty() } ?: picked.text)
                contextReranker.domainHeatTracker.recordCommittedWord(finalOut, isIncognito)
                clearInternal(isExplicitClear = false)
                lastCommittedText = finalOut
                return EngineResult.Commit(finalOut, remainComposing = false)
            }
        }
        val finalOut = t9PendingCommittedPrefix + picked.text
        clearInternal(isExplicitClear = false)
        lastCommittedText = finalOut
        return EngineResult.Commit(finalOut, remainComposing = false)
    }

    // Retain the ambiguous input, never a list of candidate indices. Every page must have
    // its own native composition so selection and further paging use the same Rime indices.
    internal data class SyllableBrowse(
        val code: String, val options: List<String>, val locked: List<String>,
        val lockCount: Int, val selected: String
    )

    private data class Flypy14ReadingSnapshot(
        val generation: Long,
        val rawCode: String,
        val tailCode: String,
        val pendingPrefix: String,
        val hasInCompPrefix: Boolean,
        val hasLockedSyllables: Boolean,
        val baseOptions: List<String>,
        val rimeMeta: List<com.typefree.rime.RimeCandidate>,
        val rimeHasMore: Boolean
    )

    private data class Flypy14BrowseBaseSnapshot(
        val cacheGeneration: Long,
        val baseCode: String,
        val lockCount: Int,
        val options: List<String>,
        val candidates: List<FlypyCandidate>,
        val indexMap: IntArray,
        val rimeMeta: List<com.typefree.rime.RimeCandidate>,
        val mixedPreedit: String,
        val mixedHasMore: Boolean
    )

    internal var syllableBrowse: SyllableBrowse? = null
        private set

    @Volatile
    private var flypy14ReadingOrderFrozen: Boolean = false
    private var flypy14FrozenOptions: List<String>? = null
    private var flypy14ReadingSnapshot: Flypy14ReadingSnapshot? = null
    private var flypy14BrowseBaseSnapshot: Flypy14BrowseBaseSnapshot? = null
    private var flypy14PrecomputedPages: Map<String, Flypy14ReadingPolicy.PrecomputedAdjacentPage> = emptyMap()
    private var flypy14ReadingCacheGeneration: Long = 0L

    internal var lastBrowseUsedPrecomputed: Boolean = false
        private set
    internal var lastBrowsePrecomputedMatchCount: Int = 0
        private set

    internal val isFlypy14ReadingOrderFrozen: Boolean
        get() = flypy14ReadingOrderFrozen

    internal fun precomputedAdjacentPagesForTest(): Map<String, Flypy14ReadingPolicy.PrecomputedAdjacentPage> {
        return synchronized(statePublishLock) { LinkedHashMap(flypy14PrecomputedPages) }
    }

    internal fun finishSyllableBrowse() {
        val wasBrowsing = syllableBrowse != null
        syllableBrowse = null
        if (wasBrowsing) {
            invalidateFlypy14ReadingState()
            synchronized(statePublishLock) {
                val cur = _state.value
                if (cur.activeSyllable.isNotEmpty()) {
                    _state.value = cur.copy(activeSyllable = "")
                }
            }
        }
    }

    internal fun confirmFlypy14Browse(): Boolean {
        if (!isFlypy14Mode || !Flypy14Ux.BROWSE) return false
        val activeBrowse = syllableBrowse ?: return false
        if (activeBrowse.selected.isEmpty() || currentRawCode.isEmpty()) {
            syllableBrowse = null
            synchronized(statePublishLock) {
                val cur = _state.value
                if (cur.activeSyllable.isNotEmpty()) {
                    _state.value = cur.copy(activeSyllable = "")
                }
            }
            return false
        }
        if (flypy14LockedSegments.size <= activeBrowse.lockCount) {
            syllableBrowse = null
            invalidateFlypy14ReadingState()
            synchronized(statePublishLock) {
                val cur = _state.value
                if (cur.activeSyllable.isNotEmpty()) {
                    _state.value = cur.copy(activeSyllable = "")
                }
            }
            return false
        }
        freezeCandidates()
        resetFlypy14BrowseAndCache()
        synchronized(statePublishLock) {
            val currentState = _state.value
            val lockedSylList = if (lastInCompPrefixEmpty) {
                flypy14LockedSegments.map { it.lockedSyllable }
            } else {
                emptyList()
            }
            val nextState = currentState.copy(
                rawCode = currentRawCode.ifEmpty { t9PendingCommittedPrefix },
                lockedSyllables = lockedSylList,
                activeSyllable = ""
            )
            _state.value = nextState
            if (nextState.t9Syllables.isNotEmpty()) {
                refreshFlypy14BrowseCacheLocked(
                    baseCode = currentRawCode,
                    lockCount = flypy14LockedSegments.size,
                    options = nextState.t9Syllables,
                    active = "",
                    candidates = nextState.candidates,
                    indexMap = flypy14CandidateRimeIndexMap,
                    rimeMeta = lastRimeCandidatesForHistory,
                    mixedPreedit = nextState.preedit,
                    mixedHasMore = nextState.hasMore
                )
            }
        }
        bumpFlypy14InputRevision()
        return true
    }

    private fun isFlypy14BridgeReadyForUndo(): Boolean {
        if (!isFlypy14Mode || externalEnhancedSchemePredicate(inputScheme) || isIncognito) return false
        if (rimeBridge.activeSchemaId != resolveSchemaId(InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)) return false
        if (!rimeBridge.isDeployed) return false
        if (rimeBridge is RimeBridge && (!rimeBridge.isNativeLoaded || rimeBridge.isDeploying)) {
            return false
        }
        return true
    }

    private fun reconstructFlypy14OriginalMergedCode(
        code: String,
        segments: List<Flypy14LockedSegment>
    ): String {
        var work = code
        for (i in segments.lastIndex downTo 0) {
            val seg = segments[i]
            if (seg.startIndex >= 0 && seg.endIndex <= work.length &&
                work.substring(seg.startIndex, seg.endIndex) == seg.lockedCode
            ) {
                work = work.substring(0, seg.startIndex) +
                    seg.origTokens +
                    work.substring(seg.endIndex)
            }
        }
        return work.replace("''", "'").trim('\'')
    }

    private fun pruneInvalidFlypy14LockedSegments(code: String) {
        while (flypy14LockedSegments.isNotEmpty()) {
            val last = flypy14LockedSegments.last()
            val valid = last.startIndex >= 0 &&
                last.endIndex <= code.length &&
                code.substring(last.startIndex, last.endIndex) == last.lockedCode
            if (valid) break
            flypy14LockedSegments.removeLast()
        }
    }

    internal fun captureFlypy14Composition(): Flypy14CompositionSnapshot? {
        if (!isFlypy14BridgeReadyForUndo()) return null
        if (currentRawCode.isEmpty() && t9PendingCommittedPrefix.isEmpty()) return null

        val capturedRevision = flypy14InputRevision
        val schemaId = rimeBridge.activeSchemaId
        val modelVersion = neuralModelVersion()
        val modelGen = neuralModelGeneration
        val neuralReady = neuralAvailable()
        val pendingPrefix = t9PendingCommittedPrefix
        val activeBrowse = syllableBrowse

        if (currentRawCode.startsWith(";")) {
            if (activeBrowse != null || flypy14LockedSegments.isNotEmpty()) return null
            return Flypy14CompositionSnapshot(
                schemaId = schemaId,
                neuralModelVersion = modelVersion,
                neuralModelGeneration = modelGen,
                neuralAvailable = neuralReady,
                rawCode = currentRawCode,
                mergedRawCode = currentRawCode,
                remainingCode = currentRawCode,
                pendingCommittedPrefix = "",
                inCompPrefix = "",
                lockedSegments = emptyList(),
                browse = null,
                nativeSelectionSteps = emptyList(),
                maxCandidates = maxOf(currentMaxCandidates, DEFAULT_PAGE_SIZE),
                engineInstanceId = engineInstanceId,
                capturedInputRevision = capturedRevision
            )
        }

        if (currentRawCode.isEmpty()) {
            return Flypy14CompositionSnapshot(
                schemaId = schemaId,
                neuralModelVersion = modelVersion,
                neuralModelGeneration = modelGen,
                neuralAvailable = neuralReady,
                rawCode = "",
                mergedRawCode = "",
                remainingCode = "",
                pendingCommittedPrefix = pendingPrefix,
                inCompPrefix = "",
                lockedSegments = emptyList(),
                browse = null,
                nativeSelectionSteps = emptyList(),
                maxCandidates = maxOf(currentMaxCandidates, DEFAULT_PAGE_SIZE),
                engineInstanceId = engineInstanceId,
                capturedInputRevision = capturedRevision
            )
        }

        val rimeCtx = rimeBridge.getContext(maxOf(currentMaxCandidates, DEFAULT_PAGE_SIZE))
        if (rimeCtx.rawInput.isEmpty() && rimeCtx.preedit.isEmpty() && rimeCtx.candidates.isEmpty()) {
            return null
        }
        val (inCompPrefix, tailRaw) = T9PinyinHelper.splitRimePreedit(
            rimeCtx.preedit.ifEmpty { currentRawCode }
        )

        if (inCompPrefix.isNotEmpty()) {
            if (activeBrowse != null || flypy14LockedSegments.isNotEmpty()) return null
            if (!flypy14NativeSelectionHistoryValid || flypy14NativeSelectionHistory.isEmpty()) return null
            if (flypy14NativeSelectionHistory.last().expectedInCompPrefixAfter != inCompPrefix) return null
            var prevRaw = ""
            for (step in flypy14NativeSelectionHistory) {
                if (step.rimeCandidateIndex < 0 || step.expectedCandidateText.isEmpty()) return null
                if (step.rawCodeAtSelection.isEmpty() || !step.rawCodeAtSelection.startsWith(prevRaw)) return null
                prevRaw = step.rawCodeAtSelection
            }
            if (!currentRawCode.startsWith(prevRaw)) return null

            val stepsCopy = flypy14NativeSelectionHistory.map { step ->
                Flypy14CompositionSnapshot.NativeSelectionStep(
                    rawCodeAtSelection = step.rawCodeAtSelection,
                    rimeCandidateIndex = step.rimeCandidateIndex,
                    expectedCandidateText = step.expectedCandidateText,
                    expectedInCompPrefixAfter = step.expectedInCompPrefixAfter
                )
            }
            return Flypy14CompositionSnapshot(
                schemaId = schemaId,
                neuralModelVersion = modelVersion,
                neuralModelGeneration = modelGen,
                neuralAvailable = neuralReady,
                rawCode = currentRawCode,
                mergedRawCode = currentRawCode,
                remainingCode = tailRaw.replace(" ", ""),
                pendingCommittedPrefix = pendingPrefix,
                inCompPrefix = inCompPrefix,
                lockedSegments = emptyList(),
                browse = null,
                nativeSelectionSteps = stepsCopy,
                maxCandidates = maxOf(currentMaxCandidates, DEFAULT_PAGE_SIZE),
                engineInstanceId = engineInstanceId,
                capturedInputRevision = capturedRevision
            )
        }

        val hasTempBrowse = activeBrowse != null && activeBrowse.selected.isNotEmpty()
        val baseCode = if (hasTempBrowse) activeBrowse!!.code else currentRawCode
        if (baseCode.isEmpty()) return null
        val realLockCount = if (hasTempBrowse) {
            activeBrowse!!.lockCount.coerceIn(0, flypy14LockedSegments.size)
        } else {
            flypy14LockedSegments.size
        }
        val realSegments = ArrayList<Flypy14LockedSegment>(realLockCount)
        for (i in 0 until realLockCount) {
            val seg = flypy14LockedSegments[i]
            if (seg.startIndex < 0 || seg.endIndex > baseCode.length ||
                baseCode.substring(seg.startIndex, seg.endIndex) != seg.lockedCode
            ) {
                return null
            }
            realSegments.add(seg)
        }
        val mergedRawCode = reconstructFlypy14OriginalMergedCode(baseCode, realSegments)
        val remainingCode = if (realSegments.isNotEmpty()) {
            baseCode.substring(realSegments.last().endIndex).trimStart('\'')
        } else {
            baseCode
        }
        val snapshotBrowse = if (hasTempBrowse) {
            Flypy14CompositionSnapshot.BrowseState(
                baseCode = activeBrowse!!.code,
                options = activeBrowse.options.toList(),
                locked = activeBrowse.locked.toList(),
                lockCount = realLockCount,
                selected = activeBrowse.selected
            )
        } else {
            null
        }
        return Flypy14CompositionSnapshot(
            schemaId = schemaId,
            neuralModelVersion = modelVersion,
            neuralModelGeneration = modelGen,
            neuralAvailable = neuralReady,
            rawCode = baseCode,
            mergedRawCode = mergedRawCode,
            remainingCode = remainingCode,
            pendingCommittedPrefix = pendingPrefix,
            inCompPrefix = "",
            lockedSegments = realSegments.map { seg ->
                Flypy14CompositionSnapshot.LockedSegment(
                    lockedCode = seg.lockedCode,
                    origTokens = seg.origTokens,
                    startIndex = seg.startIndex,
                    endIndex = seg.endIndex,
                    lockedSyllable = seg.lockedSyllable
                )
            },
            browse = snapshotBrowse,
            nativeSelectionSteps = emptyList(),
            maxCandidates = maxOf(currentMaxCandidates, DEFAULT_PAGE_SIZE),
            engineInstanceId = engineInstanceId,
            capturedInputRevision = capturedRevision
        )
    }

    internal fun restoreFlypy14Composition(snapshot: Flypy14CompositionSnapshot): Boolean {
        if (!isFlypy14BridgeReadyForUndo()) return false
        if (isComposing || _state.value.isComposing || _state.value.rawCode.isNotEmpty()) return false
        if (snapshot.engineInstanceId <= 0L || snapshot.engineInstanceId != engineInstanceId) return false
        if (snapshot.capturedInputRevision < 0L) return false
        val expectedRevision = snapshot.capturedInputRevision + 1L
        val currentRevision = flypy14InputRevision
        if (currentRevision != expectedRevision || lastExplicitClearRevision != currentRevision) return false
        if (snapshot.schemaId != resolveSchemaId(InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)) return false
        if (rimeBridge.activeSchemaId != snapshot.schemaId) return false
        if (neuralModelVersion() != snapshot.neuralModelVersion) return false
        if (neuralModelGeneration != snapshot.neuralModelGeneration) return false
        if (neuralAvailable() != snapshot.neuralAvailable) return false
        if (snapshot.rawCode.isEmpty() && snapshot.pendingCommittedPrefix.isEmpty()) return false

        if (snapshot.inCompPrefix.isNotEmpty()) {
            if (snapshot.browse != null || snapshot.lockedSegments.isNotEmpty()) return false
            if (snapshot.nativeSelectionSteps.isEmpty() || snapshot.rawCode.isEmpty()) return false
            var prevRaw = ""
            for (step in snapshot.nativeSelectionSteps) {
                if (step.rimeCandidateIndex < 0 || step.expectedCandidateText.isEmpty()) return false
                if (step.rawCodeAtSelection.isEmpty() || !step.rawCodeAtSelection.startsWith(prevRaw)) return false
                prevRaw = step.rawCodeAtSelection
            }
            if (!snapshot.rawCode.startsWith(prevRaw)) return false
        } else {
            for (seg in snapshot.lockedSegments) {
                if (seg.startIndex < 0 || seg.endIndex > snapshot.rawCode.length ||
                    snapshot.rawCode.substring(seg.startIndex, seg.endIndex) != seg.lockedCode
                ) {
                    return false
                }
            }
            val browse = snapshot.browse
            if (browse != null) {
                if (browse.selected.isEmpty() ||
                    browse.baseCode != snapshot.rawCode ||
                    browse.lockCount != snapshot.lockedSegments.size
                ) {
                    return false
                }
                if (browse.options.isNotEmpty() && browse.selected !in browse.options) return false
                if (Flypy14ReadingPolicy.resolveLockPlan(snapshot.rawCode, browse.selected) == null) return false
            }
        }

        lastExplicitClearRevision = -1L
        freezeCandidates()
        flypy14Decoder?.reset()
        resetFlypy14BrowseAndCache()
        flypy14AdaptiveInference.resetKeystrokeCadence()
        selectionHistory?.cancelUndo()

        if (snapshot.rawCode.startsWith(";")) {
            rimeBridge.clearComposition()
            synchronized(statePublishLock) {
                t9PendingCommittedPrefix = ""
                t9LockedSegments.clear()
                flypy14LockedSegments.clear()
                flypy14NativeSelectionHistory.clear()
                flypy14NativeSelectionHistoryValid = true
                currentRawCode = snapshot.rawCode
            }
            syncState()
            bumpFlypy14InputRevision()
            return true
        }

        if (snapshot.rawCode.isEmpty()) {
            rimeBridge.clearComposition()
            synchronized(statePublishLock) {
                t9PendingCommittedPrefix = snapshot.pendingCommittedPrefix
                t9LockedSegments.clear()
                flypy14LockedSegments.clear()
                flypy14NativeSelectionHistory.clear()
                flypy14NativeSelectionHistoryValid = true
                currentRawCode = ""
            }
            syncState()
            bumpFlypy14InputRevision()
            return true
        }

        if (snapshot.inCompPrefix.isNotEmpty()) {
            val replayedOk = replayFlypy14NativeSelections(snapshot)
            if (!replayedOk) {
                clearInternal(isExplicitClear = false)
                return false
            }
            synchronized(statePublishLock) {
                t9PendingCommittedPrefix = snapshot.pendingCommittedPrefix
                t9LockedSegments.clear()
                flypy14LockedSegments.clear()
                flypy14NativeSelectionHistory.clear()
                for (step in snapshot.nativeSelectionSteps) {
                    flypy14NativeSelectionHistory.add(
                        Flypy14NativeSelectStep(
                            rawCodeAtSelection = step.rawCodeAtSelection,
                            rimeCandidateIndex = step.rimeCandidateIndex,
                            expectedCandidateText = step.expectedCandidateText,
                            expectedInCompPrefixAfter = step.expectedInCompPrefixAfter
                        )
                    )
                }
                flypy14NativeSelectionHistoryValid = true
                currentRawCode = snapshot.rawCode
            }
            syncState()
            bumpFlypy14InputRevision()
            return true
        }

        rimeBridge.clearComposition()
        val replaySnap = rimeBridge.processKeyText(snapshot.rawCode)
        val verifyCtx = if (replaySnap.rawInput.isNotEmpty() || replaySnap.preedit.isNotEmpty() || replaySnap.candidates.isNotEmpty()) {
            replaySnap
        } else {
            rimeBridge.getContext(maxOf(snapshot.maxCandidates, DEFAULT_PAGE_SIZE))
        }
        if (verifyCtx.rawInput.isEmpty() && verifyCtx.preedit.isEmpty() && verifyCtx.candidates.isEmpty()) {
            clearInternal(isExplicitClear = false)
            return false
        }

        synchronized(statePublishLock) {
            t9PendingCommittedPrefix = snapshot.pendingCommittedPrefix
            t9LockedSegments.clear()
            flypy14LockedSegments.clear()
            for (seg in snapshot.lockedSegments) {
                flypy14LockedSegments.addLast(
                    Flypy14LockedSegment(
                        lockedCode = seg.lockedCode,
                        origTokens = seg.origTokens,
                        startIndex = seg.startIndex,
                        endIndex = seg.endIndex,
                        lockedSyllable = seg.lockedSyllable
                    )
                )
            }
            flypy14NativeSelectionHistory.clear()
            flypy14NativeSelectionHistoryValid = true
            currentRawCode = snapshot.rawCode
        }
        syncState()

        val browse = snapshot.browse
        if (browse != null && browse.selected.isNotEmpty()) {
            synchronized(statePublishLock) {
                if (browse.options.isNotEmpty()) {
                    flypy14ReadingOrderFrozen = true
                    flypy14FrozenOptions = browse.options
                }
            }
            val revBeforeBrowse = flypy14InputRevision
            browseFlypy14Syllable(browse.selected)
            if (flypy14InputRevision == revBeforeBrowse) {
                bumpFlypy14InputRevision()
            }
        } else {
            bumpFlypy14InputRevision()
        }
        return true
    }

    private fun replayFlypy14NativeSelections(snapshot: Flypy14CompositionSnapshot): Boolean {
        rimeBridge.setOption("_incognito", true)
        rimeBridge.setOption("enable_user_dict", false)
        try {
            rimeBridge.clearComposition()
            var replayedSoFar = ""
            for (step in snapshot.nativeSelectionSteps) {
                if (!step.rawCodeAtSelection.startsWith(replayedSoFar)) return false
                val delta = step.rawCodeAtSelection.removePrefix(replayedSoFar)
                if (delta.isNotEmpty()) {
                    rimeBridge.processKeyText(delta)
                }
                replayedSoFar = step.rawCodeAtSelection
                val fetchLimit = maxOf(snapshot.maxCandidates, step.rimeCandidateIndex + 1, DEFAULT_PAGE_SIZE)
                val ctx = rimeBridge.getContext(fetchLimit)
                if (ctx.rawInput != step.rawCodeAtSelection) return false
                val cand = ctx.candidates.getOrNull(step.rimeCandidateIndex) ?: return false
                if (cand.text != step.expectedCandidateText || cand.isFullCoverage) return false
                val committed = rimeBridge.selectCandidate(step.rimeCandidateIndex)
                if (committed != null) return false
                val afterCtx = rimeBridge.getContext(maxOf(snapshot.maxCandidates, DEFAULT_PAGE_SIZE))
                val (afterPrefix, _) = T9PinyinHelper.splitRimePreedit(afterCtx.preedit)
                if (afterPrefix != step.expectedInCompPrefixAfter) return false
            }
            if (!snapshot.rawCode.startsWith(replayedSoFar)) return false
            val tailDelta = snapshot.rawCode.removePrefix(replayedSoFar)
            if (tailDelta.isNotEmpty()) {
                rimeBridge.processKeyText(tailDelta)
            }
            val finalCtx = rimeBridge.getContext(maxOf(snapshot.maxCandidates, DEFAULT_PAGE_SIZE))
            val (finalPrefix, _) = T9PinyinHelper.splitRimePreedit(finalCtx.preedit)
            if (finalPrefix != snapshot.inCompPrefix || finalCtx.rawInput != snapshot.rawCode) {
                return false
            }
            return true
        } finally {
            applySessionOptions()
        }
    }

    private fun resetFlypy14BrowseAndCache() {
        syllableBrowse = null
        invalidateFlypy14ReadingState()
    }

    private fun invalidateFlypy14ReadingState() {
        synchronized(statePublishLock) {
            flypy14ReadingCacheGeneration++
            flypy14ReadingOrderFrozen = false
            flypy14FrozenOptions = null
            flypy14ReadingSnapshot = null
            flypy14BrowseBaseSnapshot = null
            flypy14PrecomputedPages = emptyMap()
            lastBrowseUsedPrecomputed = false
            lastBrowsePrecomputedMatchCount = 0
        }
    }

    private fun refreshFlypy14BrowseCacheLocked(
        baseCode: String,
        lockCount: Int,
        options: List<String>,
        active: String,
        candidates: List<FlypyCandidate>,
        indexMap: IntArray,
        rimeMeta: List<com.typefree.rime.RimeCandidate>,
        mixedPreedit: String,
        mixedHasMore: Boolean
    ) {
        if (!isFlypy14Mode || baseCode.isEmpty() || baseCode.startsWith(";") || options.isEmpty()) {
            flypy14BrowseBaseSnapshot = null
            flypy14PrecomputedPages = emptyMap()
            return
        }
        val gen = flypy14ReadingCacheGeneration
        val baseSnap = Flypy14BrowseBaseSnapshot(
            cacheGeneration = gen,
            baseCode = baseCode,
            lockCount = lockCount,
            options = options,
            candidates = candidates.toList(),
            indexMap = indexMap.copyOf(),
            rimeMeta = rimeMeta,
            mixedPreedit = mixedPreedit,
            mixedHasMore = mixedHasMore
        )
        flypy14BrowseBaseSnapshot = baseSnap
        flypy14PrecomputedPages = Flypy14ReadingPolicy.precomputeAdjacentPages(
            generation = gen,
            baseCode = baseCode,
            lockCount = lockCount,
            options = options,
            active = active,
            baseRankedCandidates = baseSnap.candidates,
            baseRimeIndexMap = baseSnap.indexMap,
            baseRimeMeta = baseSnap.rimeMeta,
            mixedPreedit = mixedPreedit,
            mixedHasMore = mixedHasMore,
            allowContextOrder = !isIncognito && !isFixedCandidateOrder && lockCount == 0,
            readingResolver = { code, text -> flypy14SlotCharIndex.readingForCandidate(code, text) }
        )
    }

    private fun precomputeFromExistingBaseLocked(baseSnap: Flypy14BrowseBaseSnapshot, active: String) {
        if (!isFlypy14Mode || baseSnap.cacheGeneration != flypy14ReadingCacheGeneration) {
            flypy14PrecomputedPages = emptyMap()
            return
        }
        flypy14PrecomputedPages = Flypy14ReadingPolicy.precomputeAdjacentPages(
            generation = baseSnap.cacheGeneration,
            baseCode = baseSnap.baseCode,
            lockCount = baseSnap.lockCount,
            options = baseSnap.options,
            active = active,
            baseRankedCandidates = baseSnap.candidates,
            baseRimeIndexMap = baseSnap.indexMap,
            baseRimeMeta = baseSnap.rimeMeta,
            mixedPreedit = baseSnap.mixedPreedit,
            mixedHasMore = baseSnap.mixedHasMore,
            allowContextOrder = !isIncognito && !isFixedCandidateOrder && baseSnap.lockCount == 0,
            readingResolver = { code, text -> flypy14SlotCharIndex.readingForCandidate(code, text) }
        )
    }

    private fun getValidPrecomputedPageLocked(
        baseCode: String,
        lockCount: Int,
        target: String
    ): Flypy14ReadingPolicy.PrecomputedAdjacentPage? {
        if (!isFlypy14Mode) return null
        val page = flypy14PrecomputedPages[target] ?: return null
        if (page.generation != flypy14ReadingCacheGeneration) return null
        if (page.baseCode != baseCode || page.lockCount != lockCount || page.targetReading != target) return null
        return page
    }

    private fun resolveAsyncFlypy14SyllablesLocked(
        gen: Long,
        expectedScheme: InputScheme,
        expectedRawCode: String,
        updatedCandidates: List<FlypyCandidate>,
        updatedIndexMap: IntArray,
        nextPreedit: String,
        nextHasMore: Boolean
    ): List<String>? {
        if (expectedScheme != InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14) return null
        if (syllableBrowse != null || flypy14ReadingOrderFrozen) return null
        val snap = flypy14ReadingSnapshot ?: return null
        if (snap.generation != gen || snap.rawCode != expectedRawCode) return null
        if (snap.baseOptions.isEmpty()) return null
        val reordered = Flypy14ReadingPolicy.reorderOptions(
            tailCode = snap.tailCode,
            baseOptions = snap.baseOptions,
            rankedCandidates = updatedCandidates,
            rimeIndexMap = updatedIndexMap,
            rimeMeta = snap.rimeMeta,
            rawCode = snap.rawCode,
            isFlypy14Mode = true,
            isIncognito = isIncognito,
            isFixedCandidateOrder = isFixedCandidateOrder,
            hasLockedSyllables = snap.hasLockedSyllables || flypy14LockedSegments.isNotEmpty(),
            hasPendingOrInCompPrefix = snap.hasInCompPrefix || snap.pendingPrefix.isNotEmpty(),
            readingResolver = { code, text -> flypy14SlotCharIndex.readingForCandidate(code, text) }
        )
        refreshFlypy14BrowseCacheLocked(
            baseCode = snap.rawCode,
            lockCount = flypy14LockedSegments.size,
            options = reordered,
            active = "",
            candidates = updatedCandidates,
            indexMap = updatedIndexMap,
            rimeMeta = snap.rimeMeta,
            mixedPreedit = nextPreedit,
            mixedHasMore = nextHasMore
        )
        return reordered
    }

    private fun syllableWorkCode(): String {
        val ctx = rimeBridge.getContext(currentMaxCandidates)
        val (prefix, tail) = T9PinyinHelper.splitRimePreedit(ctx.preedit)
        if (prefix.isEmpty()) return currentRawCode
        // Detach a partially chosen Hanzi prefix once, before replaying the remaining keys.
        t9PendingCommittedPrefix += prefix
        t9LockedSegments.clear()
        flypy14LockedSegments.clear()
        flypy14NativeSelectionHistory.clear()
        flypy14NativeSelectionHistoryValid = true
        return tail.replace(" ", "")
    }

    /**
     * Picks a 14-key reading from the syllable strip: when unconsumed letters remain after the
     * newly locked segment, confirm the browse immediately to advance and sync remaining readings;
     * otherwise keep temporary browse active on the final segment so the user can still switch it.
     */
    internal fun pickFlypy14Reading(target: String) {
        if (!isFlypy14Mode || target.isEmpty()) return
        if (target != syllableBrowse?.selected.orEmpty()) {
            browseSyllable(target)
        }
        val browse = syllableBrowse ?: return
        if (browse.selected != target || flypy14LockedSegments.size <= browse.lockCount) return
        val tailStart = flypy14LockedSegments.lastOrNull()?.endIndex ?: return
        if (tailStart in 0 until currentRawCode.length &&
            (tailStart until currentRawCode.length).any { currentRawCode[it].isLetter() }
        ) {
            confirmFlypy14Browse()
        }
    }

    /** Empty means the original mixed page. Null accepts the lock and advances a slot. */
    internal fun browseSyllable(target: String?) {
        materializePendingSilentFrameIfAny()
        if ((!isT9Mode && !isFlypy14Mode) || currentRawCode.isEmpty()) return
        if (isFlypy14Mode) {
            browseFlypy14Syllable(target)
            return
        }
        val state = _state.value
        val previous = syllableBrowse
        if (target == null) {
            if (state.t9Syllables.isNotEmpty()) {
                finishSyllableBrowse()
                if (previous != null) bumpFlypy14InputRevision()
            }
            return
        }
        val options = previous?.options ?: state.t9Syllables
        if (target == previous?.selected.orEmpty() || (target.isNotEmpty() && target !in options)) return
        val base = previous ?: SyllableBrowse(
            syllableWorkCode(), options, state.lockedSyllables,
            t9LockedSegments.size, ""
        )
        if (base.code.isEmpty()) return
        freezeCandidates()
        while (t9LockedSegments.size > base.lockCount) t9LockedSegments.removeLast()
        currentRawCode = base.code
        // Build the lock from the same ambiguous code, without publishing an intermediate page.
        if (target.isNotEmpty()) {
            syllableBrowse = base.copy(selected = target)
            applyT9Lock(target, base.code, System.currentTimeMillis())
        }
        if (currentRawCode == base.code) {
            finishSyllableBrowse()
            rimeBridge.clearComposition()
            rimeBridge.processKeyText(base.code)
            syncState()
            bumpFlypy14InputRevision()
        }
        freezeCandidates()
        if (_state.value.hasMore && _state.value.candidates.size < 60) requestMoreCandidates(60)
    }

    private fun browseFlypy14Syllable(target: String?) {
        val state = _state.value
        val previous = syllableBrowse
        if (target == null) {
            if (Flypy14Ux.BROWSE && previous != null && previous.selected.isNotEmpty()) {
                confirmFlypy14Browse()
                return
            }
            if (state.t9Syllables.isNotEmpty()) {
                resetFlypy14BrowseAndCache()
                synchronized(statePublishLock) {
                    val cur = _state.value
                    if (cur.activeSyllable.isNotEmpty()) {
                        _state.value = cur.copy(activeSyllable = "")
                    }
                    refreshFlypy14BrowseCacheLocked(
                        baseCode = currentRawCode,
                        lockCount = flypy14LockedSegments.size,
                        options = state.t9Syllables,
                        active = "",
                        candidates = state.candidates,
                        indexMap = flypy14CandidateRimeIndexMap,
                        rimeMeta = lastRimeCandidatesForHistory,
                        mixedPreedit = state.preedit,
                        mixedHasMore = state.hasMore
                    )
                }
                if (previous != null) bumpFlypy14InputRevision()
            }
            return
        }
        val options = previous?.options ?: flypy14FrozenOptions ?: state.t9Syllables
        if (target == previous?.selected.orEmpty() || (target.isNotEmpty() && target !in options)) return
        val base = previous ?: SyllableBrowse(
            code = syllableWorkCode(),
            options = options,
            locked = state.lockedSyllables,
            lockCount = flypy14LockedSegments.size,
            selected = ""
        )
        if (base.code.isEmpty()) return

        freezeCandidates()
        val baseSnap: Flypy14BrowseBaseSnapshot = synchronized(statePublishLock) {
            flypy14ReadingOrderFrozen = true
            flypy14FrozenOptions = base.options
            val existing = flypy14BrowseBaseSnapshot
            if (existing != null &&
                existing.cacheGeneration == flypy14ReadingCacheGeneration &&
                existing.baseCode == base.code &&
                existing.lockCount == base.lockCount
            ) {
                if (existing.options != base.options) {
                    val updated = existing.copy(options = base.options)
                    flypy14BrowseBaseSnapshot = updated
                    updated
                } else {
                    existing
                }
            } else {
                val created = Flypy14BrowseBaseSnapshot(
                    cacheGeneration = flypy14ReadingCacheGeneration,
                    baseCode = base.code,
                    lockCount = base.lockCount,
                    options = base.options,
                    candidates = state.candidates.toList(),
                    indexMap = flypy14CandidateRimeIndexMap.copyOf(),
                    rimeMeta = lastRimeCandidatesForHistory,
                    mixedPreedit = state.preedit,
                    mixedHasMore = state.hasMore
                )
                flypy14BrowseBaseSnapshot = created
                created
            }
        }

        while (flypy14LockedSegments.size > base.lockCount) flypy14LockedSegments.removeLast()
        currentRawCode = base.code

        if (target.isNotEmpty()) {
            val cached = synchronized(statePublishLock) {
                getValidPrecomputedPageLocked(base.code, base.lockCount, target)
            }
            val lockPlan = cached?.lockPlan ?: Flypy14ReadingPolicy.resolveLockPlan(base.code, target)
            if (lockPlan != null) {
                syllableBrowse = base.copy(selected = target)
                for (seg in lockPlan.lockedSegments) {
                    flypy14LockedSegments.addLast(
                        Flypy14LockedSegment(
                            lockedCode = seg.lockedCode,
                            origTokens = seg.origTokens,
                            startIndex = seg.startIndex,
                            endIndex = seg.endIndex,
                            lockedSyllable = seg.lockedSyllable
                        )
                    )
                }
                currentRawCode = lockPlan.rebuiltCode
                rimeBridge.clearComposition()
                rimeBridge.processKeyText(lockPlan.rebuiltCode)
                val targetMax = maxOf(currentMaxCandidates, 60)
                var lockedCtx = rimeBridge.getContext(targetMax)
                val multiLockedNow = flypy14LockedSegments.size >= 2
                if (multiLockedNow && lockedCtx.hasMore) {
                    val singleCount = lockedCtx.candidates.count { rc ->
                        rc.text.isNotEmpty() &&
                            rc.text.codePointCount(0, rc.text.length) == 1 &&
                            LocalHanziPinyinConverter.isPureHanzi(rc.text)
                    }
                    if (singleCount < 10) {
                        val expandedMax = maxOf(targetMax, 160)
                        lockedCtx = rimeBridge.getContext(expandedMax)
                        currentMaxCandidates = expandedMax
                    } else {
                        currentMaxCandidates = targetMax
                    }
                } else {
                    currentMaxCandidates = targetMax
                }
                fetchedCount = lockedCtx.candidates.size
                lastRimeCandidatesForHistory = lockedCtx.candidates
                val (inCompPrefix, tailCodeRaw) = T9PinyinHelper.splitRimePreedit(
                    lockedCtx.preedit.ifEmpty { currentRawCode }
                )
                lastInCompPrefixEmpty = inCompPrefix.isEmpty()
                val applyPrecomputedOrder = cached != null &&
                    !isIncognito &&
                    !isFixedCandidateOrder &&
                    base.lockCount == 0
                val rawReconciled = Flypy14ReadingPolicy.reconcileWithNativeLockedSnapshot(
                    precomputed = if (applyPrecomputedOrder) cached else null,
                    nativeCandidates = lockedCtx.candidates,
                    applyPrecomputedOrder = applyPrecomputedOrder
                )
                val lockedSylList = if (inCompPrefix.isEmpty()) {
                    flypy14LockedSegments.map { it.lockedSyllable }
                } else {
                    emptyList()
                }
                val reconciled = if (lockedSylList.size >= 2) {
                    shapeFlypy14MultiLockCandidates(
                        candidates = rawReconciled.candidates,
                        rimeIndexMap = rawReconciled.rimeIndexMap,
                        rimeMeta = lockedCtx.candidates,
                        lockedSyllables = lockedSylList
                    )
                } else {
                    rawReconciled
                }
                val preeditStr = computeFlypy14Preedit(
                    candidates = reconciled.candidates,
                    indexArr = reconciled.rimeIndexMap,
                    rimeCtx = lockedCtx,
                    rawCode = currentRawCode,
                    pendingPrefix = t9PendingCommittedPrefix
                )
                val tailCode = tailCodeRaw.replace(" ", "")
                val leadIdx = reconciled.rimeIndexMap.firstOrNull() ?: -1
                val topComment = when {
                    leadIdx in lockedCtx.candidates.indices -> lockedCtx.candidates[leadIdx].comment
                    reconciled.candidates.isNotEmpty() ->
                        flypy14SlotCharIndex.readingForCandidate(currentRawCode, reconciled.candidates[0].text).orEmpty()
                    else -> lockedCtx.candidates.firstOrNull()?.comment.orEmpty()
                }
                val nextSyllables = computeFlypy14BaseSyllables(
                    tailCode = tailCode,
                    topComment = topComment,
                    leadIndex = leadIdx,
                    rimeCandidates = lockedCtx.candidates,
                    rankedRimeIndices = reconciled.rimeIndexMap
                )
                synchronized(statePublishLock) {
                    lastBrowseUsedPrecomputed = cached != null
                    lastBrowsePrecomputedMatchCount = rawReconciled.matchedPrecomputedCount
                    flypy14CandidateRimeIndexMap = reconciled.rimeIndexMap
                    _state.value = EngineState(
                        preedit = preeditStr,
                        rawCode = currentRawCode.ifEmpty { t9PendingCommittedPrefix },
                        candidates = reconciled.candidates,
                        hasMore = lockedCtx.hasMore,
                        isComposing = true,
                        t9Syllables = nextSyllables,
                        lockedSyllables = lockedSylList,
                        activeSyllable = if (Flypy14Ux.BROWSE) target else ""
                    )
                    precomputeFromExistingBaseLocked(baseSnap, active = target)
                }
                freezeCandidates()
                bumpFlypy14InputRevision()
                return
            }
        }

        // Return to the original mixed ("综合") page while keeping the frozen page order and prior locks.
        val cachedMixed = synchronized(statePublishLock) {
            getValidPrecomputedPageLocked(base.code, base.lockCount, "")
        }
        syllableBrowse = null
        rimeBridge.clearComposition()
        rimeBridge.processKeyText(base.code)
        val targetMax = maxOf(currentMaxCandidates, 60)
        val mixedCtx = rimeBridge.getContext(targetMax)
        if (cachedMixed != null &&
            Flypy14ReadingPolicy.verifyMixedSnapshotAgainstNative(cachedMixed, mixedCtx.candidates)
        ) {
            val baseCands = cachedMixed.preferredCandidates
            val baseIdxMap = cachedMixed.mixedIndexMap ?: IntArray(0)
            val seen = baseCands.mapTo(HashSet(baseCands.size + 16)) { it.text }
            val extraCands = ArrayList<FlypyCandidate>()
            val extraIdx = ArrayList<Int>()
            val startExtra = baseSnap.rimeMeta.size
            for (n in startExtra until mixedCtx.candidates.size) {
                val entry = mixedCtx.candidates[n]
                if (!seen.add(entry.text)) continue
                extraCands.add(FlypyCandidate(text = entry.text, codeHint = ""))
                extraIdx.add(n)
            }
            val restoredCands = if (extraCands.isEmpty()) baseCands else baseCands + extraCands
            val restoredIdxMap = if (extraIdx.isEmpty()) baseIdxMap else baseIdxMap + extraIdx.toIntArray()
            val restoredPreedit = cachedMixed.mixedPreedit ?: computeFlypy14Preedit(
                candidates = restoredCands,
                indexArr = restoredIdxMap,
                rimeCtx = mixedCtx,
                rawCode = base.code,
                pendingPrefix = t9PendingCommittedPrefix
            )
            currentMaxCandidates = targetMax
            fetchedCount = mixedCtx.candidates.size
            lastRimeCandidatesForHistory = mixedCtx.candidates
            val (inCompPrefix, _) = T9PinyinHelper.splitRimePreedit(mixedCtx.preedit.ifEmpty { base.code })
            lastInCompPrefixEmpty = inCompPrefix.isEmpty()
            synchronized(statePublishLock) {
                lastBrowseUsedPrecomputed = true
                lastBrowsePrecomputedMatchCount = baseCands.size
                flypy14ReadingOrderFrozen = true
                flypy14FrozenOptions = base.options
                flypy14CandidateRimeIndexMap = restoredIdxMap
                _state.value = EngineState(
                    preedit = restoredPreedit,
                    rawCode = base.code.ifEmpty { t9PendingCommittedPrefix },
                    candidates = restoredCands,
                    hasMore = mixedCtx.hasMore,
                    isComposing = true,
                    t9Syllables = base.options,
                    lockedSyllables = base.locked,
                    activeSyllable = ""
                )
                refreshFlypy14BrowseCacheLocked(
                    baseCode = base.code,
                    lockCount = base.lockCount,
                    options = base.options,
                    active = "",
                    candidates = restoredCands,
                    indexMap = restoredIdxMap,
                    rimeMeta = mixedCtx.candidates,
                    mixedPreedit = restoredPreedit,
                    mixedHasMore = mixedCtx.hasMore
                )
            }
            freezeCandidates()
            bumpFlypy14InputRevision()
            return
        }

        synchronized(statePublishLock) {
            lastBrowseUsedPrecomputed = false
            lastBrowsePrecomputedMatchCount = 0
            flypy14ReadingOrderFrozen = true
            flypy14FrozenOptions = base.options
        }
        syncState()
        freezeCandidates()
        bumpFlypy14InputRevision()
        if (_state.value.hasMore && _state.value.candidates.size < 60) requestMoreCandidates(60)
    }

    private fun shapeFlypy14MultiLockCandidates(
        candidates: List<FlypyCandidate>,
        rimeIndexMap: IntArray,
        rimeMeta: List<com.typefree.rime.RimeCandidate>,
        lockedSyllables: List<String>
    ): Flypy14ReadingPolicy.ReconciledPage {
        if (lockedSyllables.size < 2 || candidates.isEmpty()) {
            return Flypy14ReadingPolicy.ReconciledPage(candidates, rimeIndexMap, 0)
        }
        val firstSyl = lockedSyllables[0]
        val fallbackSingles = flypy14SlotCharIndex.topSingleCharsForSyllable(
            syllable = firstSyl,
            maxChars = Flypy14ReadingPolicy.MAX_MULTI_LOCK_SINGLE_CHARS
        )
        val allowCtx = !isIncognito && !isFixedCandidateOrder && allowPersonalization()
        val pairKey = if (lockedSyllables.size == 2) "${lockedSyllables[0]} ${lockedSyllables[1]}" else null
        val twoCharWeightProvider: ((String) -> Int)? = if (pairKey != null && flypy14SlotCharIndex.isLoaded) {
            { w -> flypy14SlotCharIndex.twoCharWordWeight(pairKey, w) }
        } else {
            null
        }
        val singleContextScores: Map<String, Int> = if (allowCtx && contextMatchScorer != null) {
            val (prevPrev, prev) = resolveContextPrevWords()
            val cleanPrev = prev?.trim().orEmpty()
            if (cleanPrev.isNotEmpty() && com.typefree.ime.ime.predict.PredictionStore.isValidWord(cleanPrev)) {
                val allSingles = LinkedHashSet<String>(36)
                for (c in candidates) {
                    if (c.text.codePointCount(0, c.text.length) == 1 && LocalHanziPinyinConverter.isPureHanzi(c.text)) {
                        allSingles.add(c.text)
                    }
                }
                allSingles.addAll(fallbackSingles)
                if (allSingles.isNotEmpty()) {
                    runCatching {
                        contextMatchScorer?.scoreCandidates(prevPrev, cleanPrev, allSingles.toList())
                    }.getOrNull().orEmpty()
                } else {
                    emptyMap()
                }
            } else {
                emptyMap()
            }
        } else {
            emptyMap()
        }
        val scoreProvider: ((String) -> Double)? = if (
            allowCtx && (singleContextScores.isNotEmpty() || contextReranker.domainHeatTracker.hasAnyActiveHeat())
        ) {
            { ch ->
                val ctxBoost = (singleContextScores[ch] ?: 0).coerceIn(0, CandidateContextReranker.MAX_CONTEXT_BOOST)
                val heat = contextReranker.domainHeatTracker.scoreBoostFor(ch)
                (ctxBoost + heat).toDouble()
            }
        } else {
            null
        }
        return Flypy14ReadingPolicy.shapeMultiSyllableLockedCandidates(
            candidates = candidates,
            rimeIndexMap = rimeIndexMap,
            rimeMeta = rimeMeta,
            lockedSyllables = lockedSyllables,
            fallbackSingleChars = fallbackSingles,
            singleCharScoreProvider = scoreProvider,
            twoCharWeightProvider = twoCharWeightProvider,
            allowContextualReorder = allowCtx
        )
    }

    private fun computeFlypy14BaseSyllables(
        tailCode: String,
        topComment: String,
        leadIndex: Int,
        rimeCandidates: List<com.typefree.rime.RimeCandidate>,
        rankedRimeIndices: IntArray
    ): List<String> {
        val trailingSlots = Flypy14KeyHelper.findTrailingSlotsFromFirstAmbiguous(tailCode, maxSlots = 3)
        val slot = trailingSlots.firstOrNull() ?: return emptyList()
        val commentSyllables = topComment.trim().split(' ').filter { it.isNotBlank() }
        val preferredSyl = commentSyllables.getOrNull(slot.syllableIndex)
        val rankedComments = ArrayList<String>(rankedRimeIndices.size.coerceAtMost(24))
        if (leadIndex < 0 && topComment.isNotBlank()) rankedComments.add(topComment)
        for (origIdx in rankedRimeIndices) {
            if (origIdx in rimeCandidates.indices) {
                val c = rimeCandidates[origIdx].comment
                if (c.isNotBlank()) {
                    rankedComments.add(c)
                    if (rankedComments.size >= 24) break
                }
            }
        }
        val attestedPairWeights = if (trailingSlots.size >= 2 &&
            trailingSlots[0].rawTokens.length == 2 &&
            trailingSlots[1].rawTokens.length == 2
        ) {
            flypy14SlotCharIndex.topPinyinPairsWithWeightForSlotPair(
                trailingSlots[0].rawTokens[0],
                trailingSlots[0].rawTokens[1],
                trailingSlots[1].rawTokens[0],
                trailingSlots[1].rawTokens[1]
            )
        } else {
            emptyList()
        }
        val singleSylWeights = if (slot.rawTokens.length == 2) {
            flypy14SlotCharIndex.topSingleSyllableWeightsForSlot(
                slot.rawTokens[0],
                slot.rawTokens[1]
            )
        } else {
            emptyMap()
        }
        return Flypy14KeyHelper.matchSyllableCombinations(
            tailCode = tailCode,
            candidateComments = rankedComments,
            attestedTwoSyllablePairs = attestedPairWeights.map { it.first },
            preferredSyllable = preferredSyl,
            attestedPairWeights = attestedPairWeights,
            singleSyllableWeights = singleSylWeights
        )
    }

    /**
     * Locks the leading unlocked T9 digit span into an explicit Pinyin syllable (e.g. `64426` + `"mi"` -> `"mi'426"`).
     * Works both from the beginning of a sentence and after partial candidate selection.
     */
    fun lockT9Syllable(syllable: String, nowMillis: Long = System.currentTimeMillis()): EngineResult {
        if (isFlypy14Mode) {
            return lockFlypy14Syllable(syllable, nowMillis)
        }
        if (!isT9Mode || currentRawCode.isEmpty()) return EngineResult.Consumed
        freezeCandidates()
        resetFlypy14BrowseAndCache()
        return applyT9Lock(syllable, syllableWorkCode(), nowMillis)
    }

    private fun applyT9Lock(syllable: String, workCode: String, nowMillis: Long): EngineResult {
        val cleanSyl = syllable.trim().lowercase().filter { it in 'a'..'z' }
        if (cleanSyl.isEmpty()) return EngineResult.Consumed
        val sylDigits = T9PinyinHelper.syllableToDigits(cleanSyl)
        if (sylDigits.isEmpty()) return EngineResult.Consumed


        val firstDigitIdx = workCode.indexOfFirst { it in '2'..'9' }
        if (firstDigitIdx < 0) return EngineResult.Consumed

        // Consume exactly sylDigits.length digits starting from firstDigitIdx (skipping any delimiter `'`)
        var cursor = firstDigitIdx
        var matched = 0
        while (cursor < workCode.length && matched < sylDigits.length) {
            val ch = workCode[cursor]
            if (ch == '\'') {
                cursor++
                continue
            }
            if (ch != sylDigits[matched]) {
                return EngineResult.Consumed
            }
            matched++
            cursor++
        }
        if (matched != sylDigits.length) return EngineResult.Consumed

        val rawPrefix = workCode.substring(0, firstDigitIdx)
        val normalizedPrefix = if (rawPrefix.isNotEmpty() && !rawPrefix.endsWith('\'')) {
            "$rawPrefix'"
        } else {
            rawPrefix
        }
        val rawSuffix = workCode.substring(cursor).trimStart('\'')
        val rebuilt = buildString {
            append(normalizedPrefix)
            append(cleanSyl)
            if (rawSuffix.isNotEmpty()) {
                append('\'')
                append(rawSuffix)
            }
        }

        t9LockedSegments.addLast(cleanSyl to sylDigits)
        currentRawCode = rebuilt
        rimeBridge.clearComposition()
        rimeBridge.processKeyText(rebuilt)
        syncState(nowMillis)
        bumpFlypy14InputRevision()
        return EngineResult.Consumed
    }

    /**
     * Locks one or more consecutive 14-key Xiaohe slots starting from the first ambiguous slot
     * into explicit lowercase Xiaohe codes (e.g. `"CAGO"` + `"zhong"` -> `"vs'GO"`, or
     * `"BUGC"` + `"ni hao"` -> `"ni'hc"`), recording each locked syllable individually so users
     * can unlock or backspace any syllable independently.
     */
    fun lockFlypy14Syllable(syllable: String, nowMillis: Long = System.currentTimeMillis()): EngineResult {
        if (!isFlypy14Mode || currentRawCode.isEmpty()) return EngineResult.Consumed
        val activeBrowse = syllableBrowse
        if (Flypy14Ux.BROWSE && activeBrowse != null && activeBrowse.selected.isNotEmpty()) {
            val normalized = syllable.trim().lowercase().replace(Regex("\\s+"), " ")
            val normalizedSelected = activeBrowse.selected.trim().lowercase().replace(Regex("\\s+"), " ")
            if (normalized == normalizedSelected) {
                confirmFlypy14Browse()
                return EngineResult.Consumed
            }
        }
        freezeCandidates()
        resetFlypy14BrowseAndCache()
        return applyFlypy14Lock(syllable, syllableWorkCode(), nowMillis)
    }

    private fun applyFlypy14Lock(syllable: String, workCode: String, nowMillis: Long): EngineResult {
        val lockPlan = Flypy14ReadingPolicy.resolveLockPlan(workCode, syllable) ?: return EngineResult.Consumed
        for (seg in lockPlan.lockedSegments) {
            flypy14LockedSegments.addLast(
                Flypy14LockedSegment(
                    lockedCode = seg.lockedCode,
                    origTokens = seg.origTokens,
                    startIndex = seg.startIndex,
                    endIndex = seg.endIndex,
                    lockedSyllable = seg.lockedSyllable
                )
            )
        }
        currentRawCode = lockPlan.rebuiltCode
        rimeBridge.clearComposition()
        rimeBridge.processKeyText(lockPlan.rebuiltCode)
        syncState(nowMillis)
        bumpFlypy14InputRevision()
        return EngineResult.Consumed
    }

    /**
     * Unlocks locked 14-key Pinyin syllables from the end back to [index] (inclusive), restoring their
     * ambiguous tokens so the user can re-pick any locked syllable in a multi-character phrase.
     */
    fun unlockFlypy14SyllableAt(index: Int, nowMillis: Long = System.currentTimeMillis()): EngineResult {
        freezeCandidates()
        resetFlypy14BrowseAndCache()
        if (!isFlypy14Mode || currentRawCode.isEmpty()) return EngineResult.Consumed
        if (index < 0 || index >= flypy14LockedSegments.size) return EngineResult.Consumed

        var workCode = currentRawCode
        while (flypy14LockedSegments.size > index) {
            val seg = flypy14LockedSegments.removeLast()
            if (seg.startIndex >= 0 && seg.endIndex <= workCode.length &&
                workCode.substring(seg.startIndex, seg.endIndex) == seg.lockedCode
            ) {
                workCode = workCode.substring(0, seg.startIndex) +
                    seg.origTokens +
                    workCode.substring(seg.endIndex)
            }
        }
        val cleaned = workCode.replace("''", "'").trimStart('\'')
        currentRawCode = cleaned
        rimeBridge.clearComposition()
        if (cleaned.isNotEmpty()) {
            rimeBridge.processKeyText(cleaned)
        }
        syncState(nowMillis)
        bumpFlypy14InputRevision()
        return EngineResult.Consumed
    }

    override fun clear() {
        clearInternal(isExplicitClear = true)
    }

    private fun clearInternal(isExplicitClear: Boolean) {
        flypy14Decoder?.reset()
        resetFlypy14BrowseAndCache()
        flypy14AdaptiveInference.resetKeystrokeCadence()
        val wasComposing = currentRawCode.isNotEmpty() || t9PendingCommittedPrefix.isNotEmpty()
        val handleToCancel: Flypy14ScheduledTask?
        synchronized(statePublishLock) {
            handleToCancel = clearPendingSilentFrameLocked(resetSlot0Pin = true)
            neuralCoordinator.invalidate()
            currentRawCode = ""
            lastRimeRawPreedit = ""
            t9PendingCommittedPrefix = ""
            t9LockedSegments.clear()
            flypy14LockedSegments.clear()
            flypy14NativeSelectionHistory.clear()
            flypy14NativeSelectionHistoryValid = true
            flypy14CandidateRimeIndexMap = IntArray(0)
            t9CandidateRimeIndexMap = IntArray(0)
            standardCandidateRimeIndexMap = IntArray(0)
            lastRimeCandidatesForHistory = emptyList()
            lastInCompPrefixEmpty = true
            lastFlypy14PersonalWords = emptySet()
            _state.value = EngineState()
        }
        handleToCancel?.cancel()
        NeuralRerankerBridge.cancelPending(clearPrefix = false)
        if (isFlypy14Mode && isExplicitClear) {
            Flypy14Timing.end()
        }
        currentMaxCandidates = DEFAULT_PAGE_SIZE
        fetchedCount = 0
        selectionHistory?.cancelUndo()
        if (!externalEnhancedSchemePredicate(inputScheme) || wasComposing) {
            rimeBridge.pageSize = DEFAULT_PAGE_SIZE
            rimeBridge.clearComposition()
        }
        bumpFlypy14InputRevision(isExplicitClear = isExplicitClear)
    }

    private fun awaitPendingNeuralIfMatching(timeoutMs: Long = NEURAL_SPACE_UNSEEN_WAIT_MS) {
        neuralCoordinator.awaitCurrentIfPending(timeoutMs)
    }

    override fun flush(): String {
        if (currentRawCode.isEmpty() && t9PendingCommittedPrefix.isEmpty()) return ""
        val pinnedBeforeFlush = synchronized(statePublishLock) {
            isSlot0PinnedForCurrentGenLocked()
        }
        if (!pinnedBeforeFlush) {
            awaitPendingNeuralIfMatching(NEURAL_SPACE_UNSEEN_WAIT_MS)
        }
        materializePendingSilentFrameIfAny()
        freezeCandidates()
        val prefix = t9PendingCommittedPrefix
        val cands: List<FlypyCandidate>
        val firstRimeIdx: Int?
        synchronized(statePublishLock) {
            cands = _state.value.candidates
            firstRimeIdx = when {
                isFlypy14Mode -> flypy14CandidateRimeIndexMap.firstOrNull()
                isT9Mode -> t9CandidateRimeIndexMap.firstOrNull()
                else -> standardCandidateRimeIndexMap.firstOrNull()
            }
        }
        if (cands.isNotEmpty()) {
            if (!currentRawCode.startsWith(";")) {
                if (firstRimeIdx == null || firstRimeIdx == 0) {
                    val committed = rimeBridge.commitComposition()
                    if (!committed.isNullOrEmpty()) {
                        val full = prefix + committed
                        contextReranker.domainHeatTracker.recordCommittedWord(full, isIncognito)
                        clearInternal(isExplicitClear = false)
                        lastCommittedText = full
                        return full
                    }
                } else if (firstRimeIdx > 0) {
                    val committed = rimeBridge.selectCandidate(firstRimeIdx)
                    val full = prefix + (committed?.takeIf { it.isNotEmpty() } ?: cands.first().text)
                    contextReranker.domainHeatTracker.recordCommittedWord(full, isIncognito)
                    clearInternal(isExplicitClear = false)
                    lastCommittedText = full
                    return full
                }
            }
            val firstText = prefix + cands.first().text
            contextReranker.domainHeatTracker.recordCommittedWord(firstText, isIncognito)
            clearInternal(isExplicitClear = false)
            lastCommittedText = firstText
            return firstText
        }
        val raw = prefix + currentRawCode
        clearInternal(isExplicitClear = false)
        lastCommittedText = raw
        return raw
    }

    private fun didRimeAdvanceAfterFalseProcessKey(ch: Char): Boolean {
        val probeCtx = rimeBridge.getContext(1)
        val expectedNext = currentRawCode + ch
        if (probeCtx.rawInput == expectedNext || probeCtx.rawInput.length > currentRawCode.length) {
            return true
        }
        return probeCtx.rawInput.isEmpty() &&
            probeCtx.preedit.isNotEmpty() &&
            probeCtx.preedit != lastRimeRawPreedit
    }

    private fun onCharInput(
        ch: Char,
        nowMillis: Long,
        keyStartNs: Long = System.nanoTime()
    ): EngineResult {
        // T9 9-key Pinyin mode: route digits `2-9` and syllable delimiter `'` directly into Rime `t9` schema;
        // any other character (punctuation, symbols, 0/1) flushes active composition and commits directly.
        if (isT9Mode) {
            if (T9PinyinHelper.isT9Digit(ch) || (ch == '\'' && currentRawCode.isNotEmpty())) {
                if (currentRawCode.length >= MAX_RIME_INPUT_LENGTH) {
                    return EngineResult.Consumed
                }
                if (ch == '\'' && currentRawCode.endsWith('\'')) {
                    return EngineResult.Consumed
                }
                // Auto-insert separator if appending a digit immediately after a locked letter syllable (e.g. "ni" + '4' -> "ni'4")
                if (T9PinyinHelper.isT9Digit(ch) && currentRawCode.lastOrNull() in 'a'..'z') {
                    val sepAccepted = rimeBridge.processKey('\''.code, 0)
                    if (!sepAccepted && !didRimeAdvanceAfterFalseProcessKey('\'')) {
                        return EngineResult.Consumed
                    }
                    currentRawCode += '\''
                }
                val accepted = rimeBridge.processKey(ch.code, 0)
                val autoCommit = rimeBridge.getCommit()
                if (!autoCommit.isNullOrEmpty()) {
                    val afterCtx = rimeBridge.getContext(currentMaxCandidates)
                    if (afterCtx.rawInput.isEmpty()) {
                        val full = t9PendingCommittedPrefix + autoCommit
                        clearInternal(isExplicitClear = false)
                        lastCommittedText = full
                        return EngineResult.Commit(full, remainComposing = false)
                    }
                }
                if (!accepted && !didRimeAdvanceAfterFalseProcessKey(ch)) {
                    return EngineResult.Consumed
                }
                currentRawCode += ch
                syncState(nowMillis)
                bumpFlypy14InputRevision()
                return EngineResult.Consumed
            }
            val pushed = flush()
            val out = pushed + ch
            if (out.isNotBlank()) {
                lastCommittedText = out
            }
            bumpFlypy14InputRevision()
            return EngineResult.Commit(out, remainComposing = false)
        }

        // 14-key Xiaohe Shuangpin mode: supports `;q` quick symbols, `;f` repeat commit,
        // ambiguous tap tokens (Q E T U O A D G J Z C B), exact lowercase swipe/solo letters (a-z),
        // delimiter `'`, and mixed CN-EN / English matching.
        if (isFlypy14Mode) {
            if (ch == ';' || ch == '；') {
                materializePendingSilentFrameIfAny()
                return when {
                    currentRawCode.isEmpty() -> {
                        flypy14AdaptiveInference.resetKeystrokeCadence()
                        currentRawCode = ";"
                        rimeBridge.clearComposition()
                        syncState(nowMillis)
                        bumpFlypy14InputRevision()
                        EngineResult.Consumed
                    }
                    currentRawCode == ";" -> {
                        val semiSecond = _state.value.candidates.getOrNull(1)?.text ?: "；"
                        clearInternal(isExplicitClear = false)
                        lastCommittedText = semiSecond
                        EngineResult.Commit(semiSecond, remainComposing = false)
                    }
                    _state.value.candidates.size >= 2 -> select(1)
                    else -> {
                        val pushed = flush()
                        val out = pushed + '；'
                        lastCommittedText = out
                        bumpFlypy14InputRevision()
                        EngineResult.Commit(out, remainComposing = false)
                    }
                }
            }
            if (currentRawCode.startsWith(";")) {
                if (Flypy14KeyHelper.isFlypy14InputChar(ch)) {
                    if (currentRawCode.length >= 6) {
                        val pushed = flush()
                        val follow = onCharInput(ch, nowMillis, keyStartNs)
                        return mergePushedWithFollowUp(pushed, follow)
                    }
                    currentRawCode += ch
                    syncState(nowMillis)
                    bumpFlypy14InputRevision()
                    return EngineResult.Consumed
                }
                if (currentRawCode.length == 1) {
                    val prefixCh = currentRawCode[0]
                    clearInternal(isExplicitClear = false)
                    val out = "$prefixCh$ch"
                    lastCommittedText = out
                    return EngineResult.Commit(out, remainComposing = false)
                }
                val pushed = flush()
                val out = pushed + ch
                if (out.isNotBlank()) lastCommittedText = out
                bumpFlypy14InputRevision()
                return EngineResult.Commit(out, remainComposing = false)
            }
            if (Flypy14KeyHelper.isFlypy14InputChar(ch) || (ch == '\'' && currentRawCode.isNotEmpty())) {
                if (currentRawCode.length >= MAX_RIME_INPUT_LENGTH) {
                    return EngineResult.Consumed
                }
                if (ch == '\'' && currentRawCode.endsWith('\'')) {
                    return EngineResult.Consumed
                }
                if (ch != '\'' &&
                    flypy14LockedSegments.lastOrNull()?.endIndex == currentRawCode.length &&
                    currentRawCode.isNotEmpty()
                ) {
                    val sepAccepted = rimeBridge.processKey('\''.code, 0)
                    if (!sepAccepted && !didRimeAdvanceAfterFalseProcessKey('\'')) {
                        return EngineResult.Consumed
                    }
                    currentRawCode += '\''
                }
                val accepted = rimeBridge.processKey(ch.code, 0)
                val autoCommit = rimeBridge.getCommit()
                if (!autoCommit.isNullOrEmpty()) {
                    val afterCtx = rimeBridge.getContext(currentMaxCandidates)
                    if (afterCtx.rawInput.isEmpty()) {
                        val full = t9PendingCommittedPrefix + autoCommit
                        clearInternal(isExplicitClear = false)
                        lastCommittedText = full
                        return EngineResult.Commit(full, remainComposing = false)
                    }
                }
                if (!accepted && !didRimeAdvanceAfterFalseProcessKey(ch)) {
                    return EngineResult.Consumed
                }
                currentRawCode += ch
                flypy14AdaptiveInference.recordKeystroke()
                syncStateInternal(nowMillis, fromFlypy14Keystroke = true, keyStartNs = keyStartNs)
                bumpFlypy14InputRevision()
                return EngineResult.Consumed
            }
            val pushed = flush()
            val out = pushed + ch
            if (out.isNotBlank()) {
                lastCommittedText = out
            }
            bumpFlypy14InputRevision()
            return EngineResult.Commit(out, remainComposing = false)
        }

        // 1. Semicolon (`;` / `；`) — Quick-symbol prefix when idle, secondary select (`分号次选`) when composing
        if (ch == ';' || ch == '；') {
            materializePendingSilentFrameIfAny()
            return when {
                currentRawCode.isEmpty() -> {
                    currentRawCode = ";"
                    rimeBridge.clearComposition()
                    syncState(nowMillis)
                    bumpFlypy14InputRevision()
                    EngineResult.Consumed
                }
                currentRawCode == ";" -> {
                    val semiSecond = _state.value.candidates.getOrNull(1)?.text ?: "；"
                    clearInternal(isExplicitClear = false)
                    lastCommittedText = semiSecond
                    EngineResult.Commit(semiSecond, remainComposing = false)
                }
                _state.value.candidates.size >= 2 -> {
                    select(1)
                }
                else -> {
                    val pushed = flush()
                    currentRawCode = ";"
                    rimeBridge.clearComposition()
                    syncState(nowMillis)
                    bumpFlypy14InputRevision()
                    if (pushed.isNotEmpty()) {
                        lastCommittedText = pushed
                        EngineResult.Commit(pushed, remainComposing = true)
                    } else {
                        EngineResult.Consumed
                    }
                }
            }
        }

        // 2. Uppercase letters (`Shift` / `Caps Lock`): flush active composition + commit uppercase letter
        if (ch in 'A'..'Z') {
            val pushed = flush()
            val out = pushed + ch
            lastCommittedText = out
            bumpFlypy14InputRevision()
            return EngineResult.Commit(out, remainComposing = false)
        }

        // 3. Semicolon quick symbols (`;q -> ：“`, `;w -> ？`), `;f` repeat, and `;xx` custom snippets
        if (currentRawCode.startsWith(";")) {
            if (ch !in 'a'..'z') {
                val pushed = flush()
                val out = pushed + ch
                if (out.isNotBlank()) lastCommittedText = out
                bumpFlypy14InputRevision()
                return EngineResult.Commit(out, remainComposing = false)
            }
            if (currentRawCode.length >= 6) {
                val pushed = flush()
                val follow = onCharInput(ch, nowMillis)
                return mergePushedWithFollowUp(pushed, follow)
            }
            val nextCode = currentRawCode + ch
            val nextCands = CandidateMerger.mergeCandidates(
                rawCode = nextCode,
                engineCandidates = emptyList(),
                normalizedSnippets = snippetsForCode(nextCode),
                lastCommittedText = lastCommittedText,
                nowMillis = nowMillis,
                includeBuiltInQuickSymbols = true
            )
            return when {
                nextCands.size == 1 -> {
                    val committed = nextCands[0].text
                    clearInternal(isExplicitClear = false)
                    lastCommittedText = committed
                    EngineResult.Commit(committed, remainComposing = false)
                }
                nextCands.isEmpty() -> {
                    if (currentRawCode == ";") {
                        clearInternal(isExplicitClear = false)
                        EngineResult.Consumed
                    } else {
                        val pushed = flush()
                        val follow = onCharInput(ch, nowMillis)
                        mergePushedWithFollowUp(pushed, follow)
                    }
                }
                else -> {
                    currentRawCode = nextCode
                    syncState(nowMillis)
                    bumpFlypy14InputRevision()
                    EngineResult.Consumed
                }
            }
        }

        // 4. Standard Rime input (`a-z` and syllable separator `'`)
        if (ch in 'a'..'z' || (ch == '\'' && currentRawCode.isNotEmpty())) {
            if (currentRawCode.length >= MAX_RIME_INPUT_LENGTH) {
                return EngineResult.Consumed
            }
            val accepted = rimeBridge.processKey(ch.code, 0)
            val autoCommit = rimeBridge.getCommit()
            if (!autoCommit.isNullOrEmpty()) {
                val afterCtx = rimeBridge.getContext(currentMaxCandidates)
                if (afterCtx.rawInput.isEmpty()) {
                    clearInternal(isExplicitClear = false)
                    lastCommittedText = autoCommit
                    return EngineResult.Commit(autoCommit, remainComposing = false)
                }
            }
            if (!accepted && !didRimeAdvanceAfterFalseProcessKey(ch)) {
                return EngineResult.Consumed
            }
            currentRawCode += ch
            syncState(nowMillis)
            bumpFlypy14InputRevision()
            return EngineResult.Consumed
        }

        // 5. Other characters: flush active candidate + commit character directly
        val pushed = flush()
        val out = pushed + ch
        if (out.isNotBlank()) {
            lastCommittedText = out
        }
        bumpFlypy14InputRevision()
        return EngineResult.Commit(out, remainComposing = false)
    }

    private fun onBackspace(nowMillis: Long): EngineResult {
        if (currentRawCode.isEmpty() && t9PendingCommittedPrefix.isEmpty()) return EngineResult.PassThrough
        freezeCandidates()
        if (currentRawCode.startsWith(";")) {
            currentRawCode = currentRawCode.dropLast(1)
            if (currentRawCode.isEmpty()) {
                clearInternal(isExplicitClear = false)
            } else {
                syncState(nowMillis)
                bumpFlypy14InputRevision()
            }
            return EngineResult.Consumed
        }
        if (isT9Mode || isFlypy14Mode) {
            return onT9Backspace(nowMillis)
        }

        rimeBridge.processKey(RimeBridge.XK_BackSpace, 0)
        val afterCtx = rimeBridge.getContext(currentMaxCandidates)
        val nextRaw = afterCtx.rawInput.ifEmpty { currentRawCode.dropLast(1) }
        if (nextRaw.isEmpty() && afterCtx.preedit.isEmpty()) {
            clearInternal(isExplicitClear = false)
        } else {
            currentRawCode = nextRaw
            syncState(nowMillis)
            bumpFlypy14InputRevision()
        }
        return EngineResult.Consumed
    }

    private fun onT9Backspace(nowMillis: Long): EngineResult {
        if (currentRawCode.isEmpty()) {
            if (t9PendingCommittedPrefix.isNotEmpty()) {
                t9PendingCommittedPrefix = t9PendingCommittedPrefix.dropLast(1)
                if (t9PendingCommittedPrefix.isEmpty()) {
                    clearInternal(isExplicitClear = false)
                } else {
                    syncState(nowMillis)
                    bumpFlypy14InputRevision()
                }
                return EngineResult.Consumed
            }
            return EngineResult.PassThrough
        }

        // 1. If Rime holds a partial Chinese selection inside active preedit (e.g. "今天8426 74"),
        // let Rime natively undo that partial selection first.
        val beforeCtx = rimeBridge.getContext(currentMaxCandidates)
        val (inCompPrefix, _) = T9PinyinHelper.splitRimePreedit(beforeCtx.preedit)
        if (inCompPrefix.isNotEmpty()) {
            rimeBridge.processKey(RimeBridge.XK_BackSpace, 0)
            val afterCtx = rimeBridge.getContext(currentMaxCandidates)
            currentRawCode = afterCtx.rawInput.ifEmpty { currentRawCode }
            if (isFlypy14Mode) {
                val (afterPrefix, _) = T9PinyinHelper.splitRimePreedit(afterCtx.preedit)
                if (afterPrefix.isEmpty()) {
                    flypy14NativeSelectionHistory.clear()
                    flypy14NativeSelectionHistoryValid = true
                } else if (flypy14NativeSelectionHistoryValid) {
                    while (flypy14NativeSelectionHistory.isNotEmpty() &&
                        (flypy14NativeSelectionHistory.last().expectedInCompPrefixAfter != afterPrefix ||
                            !currentRawCode.startsWith(flypy14NativeSelectionHistory.last().rawCodeAtSelection))
                    ) {
                        flypy14NativeSelectionHistory.removeAt(flypy14NativeSelectionHistory.lastIndex)
                    }
                    if (flypy14NativeSelectionHistory.isEmpty() ||
                        flypy14NativeSelectionHistory.last().expectedInCompPrefixAfter != afterPrefix
                    ) {
                        flypy14NativeSelectionHistoryValid = false
                    }
                }
            }
            syncState(nowMillis)
            bumpFlypy14InputRevision()
            return EngineResult.Consumed
        }

        // 2. If the composition ends right on a locked syllable, unlock it back to its original tokens.
        val trimmedCode = currentRawCode.trimEnd('\'')
        if (isT9Mode && t9LockedSegments.isNotEmpty() && trimmedCode.isNotEmpty() && trimmedCode.last() in 'a'..'z') {
            val (lockedSyl, origDigits) = t9LockedSegments.last()
            if (trimmedCode.endsWith(lockedSyl)) {
                t9LockedSegments.removeLast()
                val base = trimmedCode.dropLast(lockedSyl.length)
                val restored = base + origDigits
                currentRawCode = restored
                rimeBridge.clearComposition()
                rimeBridge.processKeyText(restored)
                syncState(nowMillis)
                bumpFlypy14InputRevision()
                return EngineResult.Consumed
            }
        }
        if (isFlypy14Mode && flypy14LockedSegments.isNotEmpty()) {
            val lastLocked = flypy14LockedSegments.last()
            if (trimmedCode.length == lastLocked.endIndex && trimmedCode.endsWith(lastLocked.lockedCode)) {
                flypy14LockedSegments.removeLast()
                val base = trimmedCode.dropLast(lastLocked.lockedCode.length)
                val restored = base + lastLocked.origTokens
                currentRawCode = restored
                rimeBridge.clearComposition()
                rimeBridge.processKeyText(restored)
                syncState(nowMillis)
                bumpFlypy14InputRevision()
                return EngineResult.Consumed
            }
        }

        // 3. Otherwise delete the trailing key from Rime; also prune an orphaned trailing `'` after a locked syllable.
        rimeBridge.processKey(RimeBridge.XK_BackSpace, 0)
        var afterCtx = rimeBridge.getContext(currentMaxCandidates)
        var nextRaw = afterCtx.rawInput.ifEmpty { currentRawCode.dropLast(1) }
        val hasLocked = t9LockedSegments.isNotEmpty() || flypy14LockedSegments.isNotEmpty()
        if (nextRaw.endsWith('\'') && hasLocked) {
            rimeBridge.processKey(RimeBridge.XK_BackSpace, 0)
            afterCtx = rimeBridge.getContext(currentMaxCandidates)
            nextRaw = afterCtx.rawInput.ifEmpty { nextRaw.dropLast(1) }
        }
        if (isFlypy14Mode && flypy14LockedSegments.isNotEmpty()) {
            pruneInvalidFlypy14LockedSegments(nextRaw)
        }
        if (nextRaw.isEmpty() && afterCtx.preedit.isEmpty()) {
            if (t9PendingCommittedPrefix.isNotEmpty()) {
                currentRawCode = ""
                syncState(nowMillis)
                bumpFlypy14InputRevision()
            } else {
                clearInternal(isExplicitClear = false)
            }
        } else {
            currentRawCode = nextRaw
            syncState(nowMillis)
            bumpFlypy14InputRevision()
        }
        return EngineResult.Consumed
    }

    private fun onSpace(wasSyllableBrowsingFromKey: Boolean = false): EngineResult {
        if (currentRawCode.isEmpty() && t9PendingCommittedPrefix.isEmpty()) return EngineResult.PassThrough
        val pinnedBeforeSpace = synchronized(statePublishLock) {
            isSlot0PinnedForCurrentGenLocked()
        }
        if (!pinnedBeforeSpace) {
            // Strict WYSIWYG (ADR-009): only wait up to 20ms when Frame 1 has NOT yet been shown
            // (rapid blind-typing Space). Once Frame 1 is painted, commit visible slot 0 in 0ms.
            awaitPendingNeuralIfMatching(NEURAL_SPACE_UNSEEN_WAIT_MS)
        }
        materializePendingSilentFrameIfAny()
        freezeCandidates()
        val wasSyllableBrowsing = wasSyllableBrowsingFromKey || syllableBrowse != null
        val wasFlypy14Locked = isFlypy14Mode && flypy14LockedSegments.isNotEmpty()
        val rawCodeBeforeCommit = currentRawCode
        val pairwiseKey = if (isFlypy14Mode && !wasSyllableBrowsing && !wasFlypy14Locked) {
            flypy14PairwiseKey(rawCodeBeforeCommit)
        } else {
            null
        }
        val contextBeforeCommit = if (pairwiseKey != null) resolveSurroundingContext() else null
        val rimeMetaBeforeCommit = lastRimeCandidatesForHistory
        val inCompPrefixEmptyBeforeCommit = lastInCompPrefixEmpty
        val personalWordsBeforeCommit = lastFlypy14PersonalWords
        val cands: List<FlypyCandidate>
        val indexMapBeforeCommit: IntArray
        synchronized(statePublishLock) {
            cands = _state.value.candidates
            indexMapBeforeCommit = indexMap()
        }
        return if (cands.isNotEmpty()) {
            val topText = cands[0].text
            val rawIndex = indexMapBeforeCommit.getOrNull(0) ?: -1
            val result = commitCandidate(0)
            if (result is EngineResult.Commit && isFlypy14Mode) {
                Flypy14Timing.commit(cands, 0)
            }
            if (result is EngineResult.Commit &&
                result.text == topText &&
                pairwiseKey != null &&
                inCompPrefixEmptyBeforeCommit &&
                canLearnSelection(
                    rawCode = rawCodeBeforeCommit,
                    word = result.text,
                    rawIndex = rawIndex,
                    rimeMeta = rimeMetaBeforeCommit
                )
            ) {
                val expectedSyls = expectedFlypySyllableCount(rawCodeBeforeCommit, is14Key = true)
                val losers = Flypy14PairwiseRanker.collectLosersForSelection(
                    candidates = cands,
                    indices = indexMapBeforeCommit,
                    rimeMeta = rimeMetaBeforeCommit,
                    rawCode = rawCodeBeforeCommit,
                    expectedSyllables = expectedSyls,
                    selectedIndex = 0,
                    selectedWord = result.text
                )
                val isPersonalWord = result.text in personalWordsBeforeCommit ||
                    result.text in Flypy14PersonalLexicon.shared.lookup(rawCodeBeforeCommit)
                selectionHistory?.recordFlypy14Selection(
                    key = pairwiseKey,
                    word = result.text,
                    rank = if (rawIndex >= 0) rawIndex else 0,
                    context = contextBeforeCommit,
                    recordPick = false,
                    losers = losers,
                    displayedRank = 0,
                    explicitBehindPick = false,
                    isPersonalWord = isPersonalWord
                )
            }
            result
        } else if (t9PendingCommittedPrefix.isNotEmpty()) {
            val text = flush()
            EngineResult.Commit(text, remainComposing = false)
        } else {
            clearInternal(isExplicitClear = false)
            EngineResult.Consumed
        }
    }

    private fun onEnter(): EngineResult {
        if (currentRawCode.isEmpty() && t9PendingCommittedPrefix.isEmpty()) return EngineResult.PassThrough
        if (isT9Mode || isFlypy14Mode) {
            val text = flush()
            return if (text.isNotEmpty()) {
                EngineResult.Commit(text, remainComposing = false)
            } else {
                EngineResult.Consumed
            }
        }
        val raw = currentRawCode
        clearInternal(isExplicitClear = false)
        lastCommittedText = raw
        return EngineResult.Commit(raw, remainComposing = false)
    }

    private fun onCommaOrPeriod(isComma: Boolean, commaPeriodQuickSelect: Boolean): EngineResult {
        val cnPunct = if (isComma) "，" else "。"
        if (currentRawCode.isEmpty()) {
            lastCommittedText = cnPunct
            bumpFlypy14InputRevision()
            return EngineResult.Commit(cnPunct, remainComposing = false)
        }

        materializePendingSilentFrameIfAny()
        val cands = _state.value.candidates
        if (cands.isEmpty()) {
            clearInternal(isExplicitClear = false)
            return EngineResult.Consumed
        }

        if (commaPeriodQuickSelect) {
            if (isComma && cands.size >= 2) {
                return select(1)
            }
            if (!isComma && cands.size >= 3) {
                return select(2)
            }
        }

        val firstText = flush()
        val topUp = firstText + cnPunct
        lastCommittedText = topUp
        return EngineResult.Commit(topUp, remainComposing = false)
    }

    private fun mergePushedWithFollowUp(pushed: String, follow: EngineResult): EngineResult {
        return when (follow) {
            is EngineResult.Commit -> EngineResult.Commit(
                text = pushed + follow.text,
                remainComposing = follow.remainComposing
            )
            EngineResult.Consumed, EngineResult.PassThrough -> {
                if (pushed.isNotEmpty()) {
                    EngineResult.Commit(text = pushed, remainComposing = isComposing)
                } else {
                    EngineResult.Consumed
                }
            }
        }
    }

    private fun triggerLazyNeuralRecoveryAsync() {
        val hook = ensureNeuralReady ?: return
        val dispatcher = effectivePredictNeuralDispatcher()
        if (!lazyNeuralRecoveryInFlight.compareAndSet(false, true)) return
        val task = Runnable {
            try {
                hook.invoke()
            } catch (t: Throwable) {
                neuralDiagnostics = neuralDiagnostics.copy(
                    lastStatusNote = "自愈失败: ${t.message ?: t.javaClass.simpleName}"
                )
            } finally {
                lazyNeuralRecoveryInFlight.set(false)
            }
        }
        if (dispatcher != null) {
            dispatcher.invoke(task)
        } else {
            task.run()
        }
    }

    private fun computeFlypy14Preedit(
        candidates: List<FlypyCandidate>,
        indexArr: IntArray,
        rimeCtx: com.typefree.rime.RimeContextSnapshot,
        rawCode: String,
        pendingPrefix: String
    ): String {
        val leadIndex = indexArr.firstOrNull() ?: -1
        val topComment = when {
            leadIndex in rimeCtx.candidates.indices -> rimeCtx.candidates[leadIndex].comment
            candidates.isNotEmpty() -> flypy14SlotCharIndex.readingForCandidate(rawCode, candidates[0].text).orEmpty()
            else -> rimeCtx.candidates.firstOrNull()?.comment.orEmpty()
        }
        return Flypy14KeyHelper.formatFlypy14Preedit(
            rimePreedit = rimeCtx.preedit.ifEmpty { rawCode },
            topCandidateComment = topComment,
            pendingCommittedPrefix = pendingPrefix
        ).ifEmpty { rawCode }
    }

    private fun resolveFlypy14AdaptiveScheduler(dispatcher: (Runnable) -> Unit): Flypy14AdaptiveScheduler? {
        flypy14AdaptiveSchedulerOverride?.let { return it }
        return (dispatcher as? ProductionNeuralAsyncDispatcher)?.adaptiveScheduler
    }

    private fun scheduleLatestNeuralRefinement(
        gen: Long,
        expectedRawCode: String = currentRawCode,
        expectedScheme: InputScheme = inputScheme,
        expectedContext: String? = resolveSurroundingContext(),
        expectedIncognito: Boolean = isIncognito,
        expectedFixedOrder: Boolean = isFixedCandidateOrder,
        expectedModelVersion: Long = neuralModelVersion(),
        requireNeuralAvailable: Boolean = true,
        expectedGraphVersion: Long? = null,
        expectedPersonalVersion: Long? = null,
        expectedAllowPersonalization: Boolean? = null,
        coalesceDelayMs: Long = 0L,
        delayedScheduler: Flypy14AdaptiveScheduler? = null,
        latencyClock: Flypy14AdaptiveClock? = null,
        onInferenceCompleted: ((Long) -> Unit)? = null,
        compute: () -> AsyncRefinementResult?,
        applyIndexMap: (IntArray) -> Unit
    ) {
        val dispatcher = neuralAsyncDispatcher ?: return
        if (!neuralCoordinator.isCurrent(gen)) return
        val recordFlypy14Timing = expectedScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
        if (recordFlypy14Timing) {
            Flypy14Timing.queued(gen)
        }
        neuralCoordinator.schedule(
            gen = gen,
            dispatcher = dispatcher,
            delayMs = coalesceDelayMs,
            delayedScheduler = delayedScheduler
        ) {
            var published = false
            try {
                if (!neuralCoordinator.isCurrent(gen)) return@schedule
                if (requireNeuralAvailable && (!neuralAvailable() || neuralModelVersion() != expectedModelVersion)) return@schedule
                if (expectedGraphVersion != null && Flypy14GraphIndex.shared.snapshotVersion != expectedGraphVersion) return@schedule
                if (expectedPersonalVersion != null && Flypy14PersonalLexicon.shared.snapshotVersion != expectedPersonalVersion) return@schedule
                if (expectedAllowPersonalization != null && allowPersonalization() != expectedAllowPersonalization) return@schedule
                if (recordFlypy14Timing) {
                    Flypy14Timing.started(gen)
                }
                val t0 = System.nanoTime()
                val clockStartMs = latencyClock?.nowMs()
                val updated = compute() ?: return@schedule
                if (recordFlypy14Timing) {
                    Flypy14Timing.scored(gen)
                }
                val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
                if (onInferenceCompleted != null) {
                    val measuredMs = if (clockStartMs != null) {
                        (latencyClock.nowMs() - clockStartMs).coerceAtLeast(0L)
                    } else {
                        elapsedMs
                    }
                    onInferenceCompleted(measuredMs)
                }
                if (!neuralCoordinator.isCurrent(gen)) return@schedule
                val contextUnchanged = !validateContextOnWorker ||
                    runCatching { resolveSurroundingContext() == expectedContext }.getOrDefault(false)
                if (!contextUnchanged) return@schedule
                var handleToCancel: Flypy14ScheduledTask? = null
                var publishedTopText = ""
                var publishedCandidatesForTiming: List<FlypyCandidate> = updated.candidates
                synchronized(statePublishLock) {
                    val hasExpandedMeta = updated.expandedRimeCandidates != null
                    val expandedMetaValid = !hasExpandedMeta || (
                        (updated.expectedBaseFetchedCount == null || fetchedCount == updated.expectedBaseFetchedCount) &&
                            (updated.expectedSchemaId == null || rimeBridge.activeSchemaId == updated.expectedSchemaId) &&
                            flypy14LockedSegments.isEmpty() &&
                            t9PendingCommittedPrefix.isEmpty()
                        )
                    val neuralOk = !requireNeuralAvailable ||
                        (neuralAvailable() && neuralModelVersion() == expectedModelVersion)
                    val graphVersionOk = expectedGraphVersion == null ||
                        Flypy14GraphIndex.shared.snapshotVersion == expectedGraphVersion
                    val personalVersionOk = expectedPersonalVersion == null ||
                        Flypy14PersonalLexicon.shared.snapshotVersion == expectedPersonalVersion
                    val personalizationOk = expectedAllowPersonalization == null ||
                        allowPersonalization() == expectedAllowPersonalization
                    val stillValid = neuralCoordinator.isCurrent(gen) &&
                        currentRawCode == expectedRawCode &&
                        inputScheme == expectedScheme &&
                        isIncognito == expectedIncognito &&
                        isFixedCandidateOrder == expectedFixedOrder &&
                        syllableBrowse == null &&
                        neuralOk &&
                        graphVersionOk &&
                        personalVersionOk &&
                        personalizationOk &&
                        expandedMetaValid
                    if (stillValid) {
                        val claimedSilent = pendingSilentFrame?.takeIf {
                            it.generation == gen &&
                                it.scheme == expectedScheme &&
                                it.rawCode == expectedRawCode
                        }
                        if (claimedSilent != null) {
                            handleToCancel = silentFrameTimerHandle
                            silentFrameTimerHandle = null
                            pendingSilentFrame = null
                        }
                        val currentState = claimedSilent?.state ?: _state.value
                        val pinSlot0 = claimedSilent == null && isSlot0PinnedForLocked(gen, expectedRawCode)
                        val (publishedCandidates, publishedIndexMap) = if (pinSlot0) {
                            mergeKeepingPinnedSlot0(
                                currentCandidates = currentState.candidates,
                                currentIndexMap = indexMap(),
                                updatedCandidates = updated.candidates,
                                updatedIndexMap = updated.indexMap
                            )
                        } else {
                            updated.candidates to updated.indexMap
                        }
                        val slot0PreservedDifferentTop = pinSlot0 &&
                            currentState.candidates.isNotEmpty() &&
                            updated.candidates.firstOrNull()?.text != currentState.candidates[0].text
                        applyIndexMap(publishedIndexMap)
                        val nextPreedit = if (slot0PreservedDifferentTop) {
                            currentState.preedit
                        } else {
                            updated.preedit ?: currentState.preedit
                        }
                        val nextHasMore = updated.hasMore ?: currentState.hasMore
                        val expandedCandidates = updated.expandedRimeCandidates
                        if (expandedCandidates != null) {
                            fetchedCount = expandedCandidates.size
                            currentMaxCandidates = maxOf(currentMaxCandidates, expandedCandidates.size)
                            lastRimeCandidatesForHistory = expandedCandidates
                        }
                        val currentReadingSnap = flypy14ReadingSnapshot
                        if (currentReadingSnap != null &&
                            currentReadingSnap.generation == gen &&
                            currentReadingSnap.rawCode == expectedRawCode &&
                            (expandedCandidates != null || updated.hasMore != null)
                        ) {
                            flypy14ReadingSnapshot = currentReadingSnap.copy(
                                rimeMeta = expandedCandidates ?: currentReadingSnap.rimeMeta,
                                rimeHasMore = nextHasMore
                            )
                        }
                        val nextSyllables = resolveAsyncFlypy14SyllablesLocked(
                            gen = gen,
                            expectedScheme = expectedScheme,
                            expectedRawCode = expectedRawCode,
                            updatedCandidates = publishedCandidates,
                            updatedIndexMap = publishedIndexMap,
                            nextPreedit = nextPreedit,
                            nextHasMore = nextHasMore
                        )
                        _state.value = currentState.copy(
                            candidates = publishedCandidates,
                            preedit = nextPreedit,
                            hasMore = nextHasMore,
                            t9Syllables = nextSyllables ?: currentState.t9Syllables
                        )
                        if (claimedSilent != null && publishedCandidates.isNotEmpty()) {
                            slot0PinnedGeneration = gen
                            slot0PinnedRawCode = expectedRawCode
                        }
                        published = true
                        publishedTopText = publishedCandidates.firstOrNull()?.text.orEmpty()
                        publishedCandidatesForTiming = publishedCandidates
                    }
                }
                handleToCancel?.cancel()
                if (published) {
                    if (recordFlypy14Timing) {
                        Flypy14Timing.published(gen, publishedCandidatesForTiming)
                    }
                    if (requireNeuralAvailable) {
                        val prevDiag = neuralDiagnostics
                        neuralDiagnostics = prevDiag.copy(
                            beamSuccessCount = prevDiag.beamSuccessCount + 1,
                            lastBeamLatencyMs = elapsedMs,
                            lastBeamTopText = publishedTopText,
                            lastStatusNote = "ok"
                        )
                    }
                    onAsyncCandidatesUpdated?.invoke()
                }
            } catch (t: Throwable) {
                neuralDiagnostics = neuralDiagnostics.copy(
                    lastStatusNote = "异常: ${t.message ?: t.javaClass.simpleName}"
                )
                runCatching {
                    android.util.Log.w("TypeFreeRime", "Async neural refinement failed", t)
                }
            } finally {
                if (!published && neuralCoordinator.isCurrent(gen)) {
                    flushPendingSilentFrameIfCurrent(gen)
                }
                if (recordFlypy14Timing && !published) {
                    Flypy14Timing.expired(gen)
                }
            }
        }
    }

    private fun scheduleSingleCharRefinement(
        gen: Long,
        context: String?,
        rimeCtx: com.typefree.rime.RimeContextSnapshot,
        rawCode: String,
        pendingPrefix: String,
        candidates: List<FlypyCandidate>,
        indices: IntArray,
        protectedPickWord: String?,
        prefetchedExpandedSnapshot: com.typefree.rime.RimeContextSnapshot? = null,
        instantReordered: Boolean = false,
        apply: (IntArray) -> Unit
    ): Boolean {
        if (!isFlypy14Mode || neuralAsyncDispatcher == null || !neuralAvailable() ||
            isFixedCandidateOrder || isIncognito || !allowPersonalization() ||
            pendingPrefix.isNotEmpty() || flypy14LockedSegments.isNotEmpty() ||
            syllableBrowse != null
        ) {
            return false
        }
        if (!SingleCharNeuralReranker.hasUsableChineseContext(context) ||
            !SingleCharNeuralReranker.isEligibleRawCode(rawCode)
        ) {
            return false
        }
        val scorer = neuralSentenceScorer ?: return false
        val slots = SingleCharNeuralReranker.slots(
            candidates = candidates,
            indices = indices,
            meta = rimeCtx.candidates,
            rawCode = rawCode,
            protectedText = protectedPickWord
        )
        if (slots.isEmpty()) return false
        val slotIndexSnapshot = flypy14SlotCharIndex
        val contextSnapshot = context!!
        val expectedScheme = inputScheme
        val expectedSchemaId = rimeBridge.activeSchemaId
        val expectedIncognito = isIncognito
        val expectedFixedOrder = isFixedCandidateOrder
        val baseFetchedCount = rimeCtx.candidates.size
        val pairwiseKeySnapshot = flypy14PairwiseKey(rawCode)
        val personalWordsSnapshot = lastFlypy14PersonalWords
        val historySnapshot = selectionHistory
        val requestedAtNs = System.nanoTime()
        val timeoutNs = 180_000_000L
        scheduleLatestNeuralRefinement(
            gen = gen,
            expectedRawCode = rawCode,
            expectedScheme = expectedScheme,
            expectedContext = context,
            expectedIncognito = expectedIncognito,
            expectedFixedOrder = expectedFixedOrder,
            compute = {
                if (!neuralCoordinator.isCurrent(gen)) {
                    return@scheduleLatestNeuralRefinement null
                }
                if (System.nanoTime() - requestedAtNs > timeoutNs) {
                    Flypy14Timing.timeout(gen)
                    return@scheduleLatestNeuralRefinement null
                }
                val expandedCtx = prefetchedExpandedSnapshot?.takeIf {
                    SingleCharNeuralReranker.isValidExpandedSnapshot(rimeCtx, it, rawCode)
                }
                var scoredValid = false
                val observedScorer = if (instantReordered) {
                    object : NeuralSentenceScorer {
                        override fun scoreSentences(precedingContext: String, sentences: List<String>): FloatArray =
                            scorer.scoreSentences(precedingContext, sentences)

                        override fun scoreSentencesExact(precedingContext: String, sentences: List<String>): FloatArray {
                            val scores = scorer.scoreSentencesExact(precedingContext, sentences)
                            if (scores.size == sentences.size && scores.isNotEmpty() && scores.all { it.isFinite() }) {
                                scoredValid = true
                            }
                            return scores
                        }
                    }
                } else {
                    scorer
                }
                val rawRefined = SingleCharNeuralReranker.refineExpandedPool(
                    context = contextSnapshot,
                    scorer = observedScorer,
                    candidates = candidates,
                    indices = indices,
                    baseSlots = slots,
                    baseMeta = rimeCtx.candidates,
                    rawCode = rawCode,
                    slotIndex = slotIndexSnapshot,
                    protectedText = protectedPickWord,
                    expandedMeta = expandedCtx?.candidates
                )
                if (!neuralCoordinator.isCurrent(gen)) {
                    return@scheduleLatestNeuralRefinement null
                }
                if (System.nanoTime() - requestedAtNs > timeoutNs) {
                    Flypy14Timing.timeout(gen)
                    return@scheduleLatestNeuralRefinement null
                }
                val refined = rawRefined ?: if (instantReordered && scoredValid) {
                    SingleCharNeuralReranker.ExpandedPoolRefinement(
                        candidates = candidates,
                        indices = indices,
                        usedExpandedSnapshot = false
                    )
                } else {
                    return@scheduleLatestNeuralRefinement null
                }
                val effectiveCtx = if (refined.usedExpandedSnapshot && expandedCtx != null) {
                    expandedCtx
                } else {
                    rimeCtx
                }
                val pinnedTopWord = protectedPickWord?.takeIf {
                    refined.candidates.firstOrNull()?.text == it
                }
                val (finalCandidates, finalIndices) = if (pairwiseKeySnapshot != null) {
                    Flypy14PairwiseRanker.rerankCandidates(
                        candidates = refined.candidates,
                        indices = refined.indices,
                        history = historySnapshot,
                        key = pairwiseKeySnapshot,
                        context = contextSnapshot,
                        rawCode = rawCode,
                        expectedSyllables = 1,
                        rimeMeta = effectiveCtx.candidates,
                        personalWords = personalWordsSnapshot,
                        pinnedTopWord = pinnedTopWord
                    )
                } else {
                    refined.candidates to refined.indices
                }
                val updatedPreedit = computeFlypy14Preedit(
                    candidates = finalCandidates,
                    indexArr = finalIndices,
                    rimeCtx = effectiveCtx,
                    rawCode = rawCode,
                    pendingPrefix = pendingPrefix
                )
                if (refined.usedExpandedSnapshot && expandedCtx != null) {
                    AsyncRefinementResult(
                        candidates = finalCandidates,
                        indexMap = finalIndices,
                        preedit = updatedPreedit,
                        hasMore = expandedCtx.hasMore,
                        expandedRimeCandidates = expandedCtx.candidates,
                        expectedBaseFetchedCount = baseFetchedCount,
                        expectedSchemaId = expectedSchemaId
                    )
                } else {
                    AsyncRefinementResult(finalCandidates, finalIndices, updatedPreedit)
                }
            },
            applyIndexMap = apply
        )
        return true
    }

    private fun scheduleShortPhraseRefinement(
        gen: Long,
        context: String?,
        meta: List<com.typefree.rime.RimeCandidate>,
        indices: IntArray,
        rawCode: String = currentRawCode,
        rimeCtxForPreedit: com.typefree.rime.RimeContextSnapshot? = null,
        pendingPrefix: String = t9PendingCommittedPrefix,
        candidatesSnapshot: List<FlypyCandidate> = _state.value.candidates,
        apply: (IntArray) -> Unit
    ): Boolean {
        if (neuralAsyncDispatcher == null || !neuralAvailable() || context.isNullOrBlank() ||
            isFixedCandidateOrder || isIncognito || !allowPersonalization() ||
            pendingPrefix.isNotEmpty()
        ) {
            return false
        }
        val scorer = neuralSentenceScorer ?: return false
        val candidates = candidatesSnapshot
        val allowCrossReading = isFlypy14Mode &&
            flypy14LockedSegments.isEmpty() &&
            syllableBrowse == null &&
            ShortPhraseReranker.isEligibleFlypy14TwoCharCode(rawCode) &&
            SingleCharNeuralReranker.hasUsableChineseContext(context)
        val slots = ShortPhraseReranker.slots(
            candidates = candidates,
            indices = indices,
            meta = meta,
            allowEmptyReading = inputScheme == InputScheme.RIME_PINYIN || isFlypy26Mode,
            rawCode = rawCode,
            allowCrossReadingTwoChar = allowCrossReading
        )
        if (slots.isEmpty()) return false
        val isFlypy14Snapshot = isFlypy14Mode
        val pairwiseKeySnapshot = if (isFlypy14Snapshot) flypy14PairwiseKey(rawCode) else null
        val expectedSylsSnapshot = if (isFlypy14Snapshot) expectedFlypySyllableCount(rawCode, is14Key = true) else -1
        val personalWordsSnapshot = if (isFlypy14Snapshot) lastFlypy14PersonalWords else emptySet()
        val historySnapshot = selectionHistory
        scheduleLatestNeuralRefinement(
            gen = gen,
            expectedRawCode = rawCode,
            expectedContext = context,
            compute = {
                if (!neuralCoordinator.isCurrent(gen)) return@scheduleLatestNeuralRefinement null
                val refined = ShortPhraseReranker.refine(
                    context = context,
                    scorer = scorer,
                    candidates = candidates,
                    indices = indices,
                    slots = slots,
                    meta = meta,
                    crossReadingTwoChar = allowCrossReading
                ) ?: return@scheduleLatestNeuralRefinement null
                if (!neuralCoordinator.isCurrent(gen)) return@scheduleLatestNeuralRefinement null
                val (finalCandidates, finalIndices) = if (
                    isFlypy14Snapshot &&
                    pairwiseKeySnapshot != null &&
                    expectedSylsSnapshot > 0
                ) {
                    Flypy14PairwiseRanker.rerankCandidates(
                        candidates = refined.first,
                        indices = refined.second,
                        history = historySnapshot,
                        key = pairwiseKeySnapshot,
                        context = context,
                        rawCode = rawCode,
                        expectedSyllables = expectedSylsSnapshot,
                        rimeMeta = meta,
                        personalWords = personalWordsSnapshot,
                        pinnedTopWord = null
                    )
                } else {
                    refined
                }
                val updatedPreedit = if (isFlypy14Snapshot && rimeCtxForPreedit != null) {
                    computeFlypy14Preedit(
                        candidates = finalCandidates,
                        indexArr = finalIndices,
                        rimeCtx = rimeCtxForPreedit,
                        rawCode = rawCode,
                        pendingPrefix = pendingPrefix
                    )
                } else {
                    null
                }
                AsyncRefinementResult(finalCandidates, finalIndices, updatedPreedit)
            },
            applyIndexMap = apply
        )
        return true
    }

    fun syncState(nowMillis: Long = System.currentTimeMillis()) {
        syncStateInternal(nowMillis, fromFlypy14Keystroke = false)
    }

    private fun syncStateInternal(
        nowMillis: Long = System.currentTimeMillis(),
        fromFlypy14Keystroke: Boolean = false,
        keyStartNs: Long = 0L
    ) {
        val gen = neuralCoordinator.nextGeneration()
        val prevSilentHandle = synchronized(statePublishLock) {
            clearPendingSilentFrameLocked(resetSlot0Pin = true)
        }
        prevSilentHandle?.cancel()
        NeuralRerankerBridge.cancelPending(clearPrefix = false)
        if (isFlypy14Mode) {
            val timingStartNs = if (keyStartNs > 0L) keyStartNs else System.nanoTime()
            val flypy14TimingEnabled = fromFlypy14Keystroke &&
                currentRawCode.isNotEmpty() &&
                !currentRawCode.startsWith(";") &&
                !isIncognito &&
                !isFixedCandidateOrder &&
                allowPersonalization()
            Flypy14Timing.begin(gen, flypy14TimingEnabled, timingStartNs)
        }
        if (currentRawCode.isEmpty() && t9PendingCommittedPrefix.isEmpty()) {
            flypy14Decoder?.reset()
            synchronized(statePublishLock) {
                lastRimeRawPreedit = ""
                _state.value = EngineState()
            }
            return
        }
        val surroundingCtx = resolveSurroundingContext()
        val pick = historyKey()?.let {
            selectionHistory?.best(it, if (isFlypy14Mode) surroundingCtx else null)
        }
        val (prevPrevWord, prevWord) = resolveContextPrevWords()
        val shortCode = when (inputScheme) {
            InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14, InputScheme.RIME_DOUBLE_PINYIN_FLYPY ->
                currentRawCode.length == 2
            else -> currentRawCode.length in 2..6
        }
        val contextual = shortCode && !isFixedCandidateOrder && !isIncognito &&
            contextMatchScorer != null && !prevWord.isNullOrBlank() && allowPersonalization()
        // Reserve a little headroom for changes to native ranking since the previous selection.
        val recall = if (pick != null && pick.rank >= DEFAULT_PAGE_SIZE) minOf(360, pick.rank + 12) else 0
        currentMaxCandidates = maxOf(if (contextual) 60 else DEFAULT_PAGE_SIZE, recall)
        if (isT9Mode) {
            val rimeCtx = if (currentRawCode.isNotEmpty()) {
                rimeBridge.getContext(currentMaxCandidates)
            } else {
                com.typefree.rime.RimeContextSnapshot()
            }
            fetchedCount = rimeCtx.candidates.size
            lastRimeRawPreedit = rimeCtx.preedit
            val topComment = rimeCtx.candidates.firstOrNull()?.comment.orEmpty()
            val (inCompPrefix, tailCodeRaw) = T9PinyinHelper.splitRimePreedit(
                rimeCtx.preedit.ifEmpty { currentRawCode }
            )
            lastRimeCandidatesForHistory = rimeCtx.candidates
            lastInCompPrefixEmpty = inCompPrefix.isEmpty()
            val t9RawCodeSnapshot = currentRawCode
            val tailCode = tailCodeRaw.replace(" ", "")

            val rawRimeCands = rimeCtx.candidates.map { rc ->
                // Keep T9 top candidate chips crisp (spelling hints are rendered in the floating preedit capsule)
                FlypyCandidate(text = rc.text, codeHint = "")
            }
            val useT9Neural = neuralAvailable() &&
                !isIncognito &&
                allowPersonalization() &&
                !isFixedCandidateOrder
            val canRunT9Neural = useT9Neural && inCompPrefix.isEmpty() &&
                t9PendingCommittedPrefix.isEmpty() &&
                contextReranker.isNeuralRefinementEligible(
                    rimeCandidateMeta = rimeCtx.candidates,
                    isFixedCandidateOrder = isFixedCandidateOrder,
                    hasBeamSlots = false,
                    hasNeuralScorer = neuralSentenceScorer != null,
                    hasNeuralBeamDecoder = false
                )
            val deferNeural = neuralAsyncDispatcher != null && canRunT9Neural
            val rerankedT9 = if (inCompPrefix.isEmpty() && t9PendingCommittedPrefix.isEmpty()) {
                contextReranker.rerank(
                    rimeCandidates = rawRimeCands,
                    prevPrevWord = prevPrevWord,
                    prevWord = prevWord,
                    isFixedCandidateOrder = isFixedCandidateOrder,
                    contextScorer = contextMatchScorer,
                    rimeCandidateMeta = rimeCtx.candidates,
                    neuralScorer = if (!useT9Neural || deferNeural) null else neuralSentenceScorer,
                    precedingContextOverride = surroundingCtx
                )
            } else {
                rawRimeCands.mapIndexed { idx, c -> CandidateContextReranker.IndexedCandidate(c, idx) }
            }
            val rimeTextSet = rerankedT9.mapTo(HashSet(rerankedT9.size + 4)) { it.candidate.text }
            val mixedCands = if (
                inCompPrefix.isEmpty() &&
                t9PendingCommittedPrefix.isEmpty() &&
                t9LockedSegments.isEmpty() &&
                currentRawCode.all { it in '2'..'9' }
            ) {
                t9MixedMatcher.match(
                    digits = currentRawCode,
                    hasRimeChineseCandidates = rerankedT9.isNotEmpty(),
                    existingTexts = rimeTextSet,
                    maxResults = if (rerankedT9.isEmpty()) 8 else MAX_MIXED_ENGLISH_WITH_CHINESE
                )
            } else {
                emptyList()
            }

            val t9AllowOffPageRecall = inCompPrefix.isEmpty() && t9PendingCommittedPrefix.isEmpty() && t9LockedSegments.isEmpty()

            fun assembleT9(ranked: List<CandidateContextReranker.IndexedCandidate>): Pair<List<FlypyCandidate>, IntArray> {
                val gatedRanked = gateRimeEnglishCandidates(
                    promotePick(
                        ranked = ranked,
                        pick = pick.takeIf { inCompPrefix.isEmpty() },
                        rawCode = t9RawCodeSnapshot,
                        rimeMeta = rimeCtx.candidates,
                        allowOffPageRecall = t9AllowOffPageRecall
                    )
                )
                val combined = ArrayList<FlypyCandidate>(gatedRanked.size + mixedCands.size + 1)
                val indexMap = ArrayList<Int>(gatedRanked.size + mixedCands.size + 1)
                if (gatedRanked.isEmpty()) {
                    for (mc in mixedCands) {
                        combined.add(mc)
                        indexMap.add(-1)
                    }
                    if (combined.isEmpty() && t9PendingCommittedPrefix.isNotEmpty()) {
                        combined.add(FlypyCandidate(text = t9PendingCommittedPrefix, codeHint = ""))
                        indexMap.add(-1)
                    }
                } else {
                    appendChineseWithMixedTail(
                        ranked = gatedRanked,
                        mixedCands = mixedCands,
                        combined = combined,
                        indexMap = indexMap
                    )
                }
                return combined to indexMap.toIntArray()
            }

            val (combined, indexArr) = assembleT9(rerankedT9)
            val preeditStr = T9PinyinHelper.formatT9Preedit(
                rimePreedit = rimeCtx.preedit.ifEmpty { currentRawCode },
                topCandidateComment = topComment,
                pendingCommittedPrefix = t9PendingCommittedPrefix
            ).ifEmpty { currentRawCode }

            // Derive left-rail Pinyin syllable filter options from the active unlocked digit tail
            val firstDigitIdx = tailCode.indexOfFirst { it in '2'..'9' }
            val unlockedDigits = if (firstDigitIdx >= 0) {
                tailCode.substring(firstDigitIdx).filter { it in '2'..'9' }
            } else {
                ""
            }
            val lockedPrefixCount = if (inCompPrefix.isEmpty() && firstDigitIdx > 0) {
                tailCode.substring(0, firstDigitIdx)
                    .split('\'')
                    .count { part -> part.any { it in 'a'..'z' } }
            } else {
                0
            }
            val commentSyllables = topComment.trim().split(' ').filter { it.isNotBlank() }
            val preferredSyl = commentSyllables.getOrNull(lockedPrefixCount)
            val syllables = if (unlockedDigits.isNotEmpty()) {
                T9PinyinHelper.matchLeadingSyllables(
                    unlockedDigits = unlockedDigits,
                    preferredLeadingSyllable = preferredSyl
                )
            } else {
                emptyList()
            }

            val t9ImmediateState = EngineState(
                preedit = preeditStr,
                rawCode = t9RawCodeSnapshot.ifEmpty { t9PendingCommittedPrefix },
                candidates = combined,
                hasMore = rimeCtx.hasMore,
                isComposing = true,
                t9Syllables = syllables,
                lockedSyllables = if (inCompPrefix.isEmpty()) t9LockedSegments.map { it.first } else emptyList()
            )
            val t9SilentScheduler = resolveSingleFrameScheduler(neuralAsyncDispatcher)
            val t9CanSilentFuse = t9SilentScheduler != null && singleFrameFusionWindowMs > 0L

            if (deferNeural) {
                if (t9CanSilentFuse) {
                    val droppedHandle = synchronized(statePublishLock) {
                        installPendingSilentFrameLocked(
                            PendingSilentFrame(
                                generation = gen,
                                scheme = InputScheme.RIME_T9_PINYIN,
                                rawCode = t9RawCodeSnapshot,
                                state = t9ImmediateState,
                                indexMap = indexArr,
                                applyIndexMap = { t9CandidateRimeIndexMap = it }
                            )
                        )
                    }
                    droppedHandle?.cancel()
                } else {
                    synchronized(statePublishLock) {
                        t9CandidateRimeIndexMap = indexArr
                        _state.value = t9ImmediateState
                    }
                }
                val scorer = neuralSentenceScorer
                val ctxScorer = contextMatchScorer
                val fixed = isFixedCandidateOrder
                scheduleLatestNeuralRefinement(
                    gen = gen,
                    expectedRawCode = t9RawCodeSnapshot,
                    expectedContext = surroundingCtx,
                    compute = {
                        val refined = contextReranker.rerank(
                            rimeCandidates = rawRimeCands,
                            prevPrevWord = prevPrevWord,
                            prevWord = prevWord,
                            isFixedCandidateOrder = fixed,
                            contextScorer = ctxScorer,
                            rimeCandidateMeta = rimeCtx.candidates,
                            neuralScorer = scorer,
                            precedingContextOverride = surroundingCtx
                        )
                        val assembled = assembleT9(refined)
                        AsyncRefinementResult(assembled.first, assembled.second)
                    },
                    applyIndexMap = { t9CandidateRimeIndexMap = it }
                )
                if (t9CanSilentFuse) {
                    armSilentFrameTimerIfPending(gen, t9SilentScheduler!!)
                }
            } else if (useT9Neural && inCompPrefix.isEmpty() && pick == null) {
                if (t9CanSilentFuse) {
                    val droppedHandle = synchronized(statePublishLock) {
                        installPendingSilentFrameLocked(
                            PendingSilentFrame(
                                generation = gen,
                                scheme = InputScheme.RIME_T9_PINYIN,
                                rawCode = t9RawCodeSnapshot,
                                state = t9ImmediateState,
                                indexMap = indexArr,
                                applyIndexMap = { t9CandidateRimeIndexMap = it }
                            )
                        )
                    }
                    droppedHandle?.cancel()
                    val scheduled = scheduleShortPhraseRefinement(
                        gen = gen,
                        context = surroundingCtx,
                        meta = rimeCtx.candidates,
                        indices = indexArr,
                        rawCode = t9RawCodeSnapshot,
                        candidatesSnapshot = combined
                    ) {
                        t9CandidateRimeIndexMap = it
                    }
                    if (scheduled) {
                        armSilentFrameTimerIfPending(gen, t9SilentScheduler!!)
                    } else {
                        materializePendingSilentFrameIfAny(pinSlot0 = false)
                    }
                } else {
                    synchronized(statePublishLock) {
                        t9CandidateRimeIndexMap = indexArr
                        _state.value = t9ImmediateState
                    }
                    scheduleShortPhraseRefinement(
                        gen = gen,
                        context = surroundingCtx,
                        meta = rimeCtx.candidates,
                        indices = indexArr,
                        rawCode = t9RawCodeSnapshot,
                        candidatesSnapshot = combined
                    ) {
                        t9CandidateRimeIndexMap = it
                    }
                }
            } else {
                synchronized(statePublishLock) {
                    t9CandidateRimeIndexMap = indexArr
                    _state.value = t9ImmediateState
                }
            }
            return
        }
        if (isFlypy14Mode) {
            if (currentRawCode.startsWith(";")) {
                val merged = flypy14MixedMatcher.matchPrefixedSnippets(
                    prefixedCode = currentRawCode,
                    normalizedSnippets = snippetsForCode(currentRawCode),
                    lastCommittedText = lastCommittedText,
                    nowMillis = nowMillis
                )
                synchronized(statePublishLock) {
                    flypy14CandidateRimeIndexMap = IntArray(merged.size) { -1 }
                    _state.value = EngineState(
                        preedit = currentRawCode,
                        rawCode = currentRawCode,
                        candidates = merged,
                        hasMore = false,
                        isComposing = true
                    )
                }
                return
            }

            val prefetchSingleCharExpanded = currentRawCode.isNotEmpty() &&
                neuralAsyncDispatcher != null &&
                neuralAvailable() &&
                neuralSentenceScorer != null &&
                !isIncognito &&
                !isFixedCandidateOrder &&
                allowPersonalization() &&
                flypy14LockedSegments.isEmpty() &&
                syllableBrowse == null &&
                t9PendingCommittedPrefix.isEmpty() &&
                SingleCharNeuralReranker.hasUsableChineseContext(surroundingCtx) &&
                SingleCharNeuralReranker.isEligibleRawCode(currentRawCode)
            val fetchedRimeCtx = if (currentRawCode.isNotEmpty()) {
                val fetchLimit = when {
                    flypy14LockedSegments.size >= 2 -> {
                        val expanded = maxOf(currentMaxCandidates, 160)
                        currentMaxCandidates = expanded
                        expanded
                    }
                    prefetchSingleCharExpanded -> maxOf(currentMaxCandidates, 60)
                    else -> currentMaxCandidates
                }
                rimeBridge.getContext(fetchLimit)
            } else {
                com.typefree.rime.RimeContextSnapshot()
            }
            val expandedSingleCharSnapshot = if (
                prefetchSingleCharExpanded &&
                fetchedRimeCtx.candidates.size > currentMaxCandidates
            ) {
                fetchedRimeCtx
            } else {
                null
            }
            val rimeCtx = if (expandedSingleCharSnapshot != null) {
                fetchedRimeCtx.copy(
                    candidates = fetchedRimeCtx.candidates.take(currentMaxCandidates),
                    isLastPage = false,
                    hasMore = true
                )
            } else {
                fetchedRimeCtx
            }
            fetchedCount = rimeCtx.candidates.size
            lastRimeRawPreedit = rimeCtx.preedit
            val (inCompPrefix, tailCodeRaw) = T9PinyinHelper.splitRimePreedit(
                rimeCtx.preedit.ifEmpty { currentRawCode }
            )
            lastRimeCandidatesForHistory = rimeCtx.candidates
            lastInCompPrefixEmpty = inCompPrefix.isEmpty()
            val tailCode = tailCodeRaw.replace(" ", "")

            val rawRimeCands = rimeCtx.candidates.map { rc ->
                FlypyCandidate(text = rc.text, codeHint = "")
            }
            val local = flypy14Decoder?.takeIf {
                !isIncognito &&
                    allowPersonalization() &&
                    !isFixedCandidateOrder &&
                    flypy14LockedSegments.isEmpty() &&
                    currentRawCode.any { it in 'A'..'Z' }
            }
            val useNeural = neuralAvailable() &&
                !isIncognito &&
                allowPersonalization() &&
                !isFixedCandidateOrder
            val expandBeamSlots = flypy14BeamExpansionEnabled
            val beamInputs = if (
                inCompPrefix.isEmpty() &&
                t9PendingCommittedPrefix.isEmpty() &&
                !isFixedCandidateOrder &&
                (local != null || neuralBeamDecoder != null)
            ) {
                if (!flypy14SlotCharIndex.isLoaded) {
                    triggerLazyNeuralRecoveryAsync()
                }
                val minimum = if (local != null) 2 else Flypy14SlotCharIndex.MIN_BEAM_SYLLABLES
                val initialMaxChars = if (local == null && expandBeamSlots) {
                    Flypy14SlotCharIndex.EXPANDED_MAX_CHARS_PER_SLOT
                } else {
                    Flypy14SlotCharIndex.MAX_CHARS_PER_SLOT
                }
                flypy14SlotCharIndex.resolveBeamInputsForRawCode(currentRawCode, minimum, initialMaxChars)
            } else {
                null
            }
            val beamSlots = beamInputs?.slotCharLists?.takeIf {
                it.size >= Flypy14SlotCharIndex.MIN_BEAM_SYLLABLES
            }
            val canRunFlypy14Neural = useNeural && inCompPrefix.isEmpty() &&
                t9PendingCommittedPrefix.isEmpty() &&
                contextReranker.isNeuralRefinementEligible(
                    rimeCandidateMeta = rimeCtx.candidates,
                    isFixedCandidateOrder = isFixedCandidateOrder,
                    hasBeamSlots = !beamSlots.isNullOrEmpty(),
                    hasNeuralScorer = neuralSentenceScorer != null,
                    hasNeuralBeamDecoder = neuralBeamDecoder != null,
                    beamSlotCount = beamSlots?.size ?: 0
                )
            val deferNeural = neuralAsyncDispatcher != null && canRunFlypy14Neural
            if (!deferNeural && canRunFlypy14Neural) {
                ensureNeuralReady?.invoke()
            }
            val baseNativeFlypy14 = if (inCompPrefix.isEmpty() && t9PendingCommittedPrefix.isEmpty()) {
                contextReranker.rerank(
                    rimeCandidates = rawRimeCands,
                    prevPrevWord = prevPrevWord,
                    prevWord = prevWord,
                    isFixedCandidateOrder = isFixedCandidateOrder,
                    contextScorer = contextMatchScorer,
                    rimeCandidateMeta = rimeCtx.candidates,
                    neuralScorer = null,
                    beamSlotCharLists = null,
                    neuralBeamDecoder = null,
                    beamSlotPriors = null,
                    beamBridgeWords = null,
                    precedingContextOverride = surroundingCtx
                )
            } else {
                rawRimeCands.mapIndexed { idx, c -> CandidateContextReranker.IndexedCandidate(c, idx) }
            }
            val syncScopedFlypy14Scorer = if (!deferNeural && canRunFlypy14Neural) {
                neuralSentenceScorer?.let { Flypy14SeededExactScoreCache(it) }
            } else {
                null
            }
            val neuralPrecedingCtx = surroundingCtx ?: buildString {
                val p2 = prevPrevWord?.trim().orEmpty()
                val p1 = prevWord?.trim().orEmpty()
                if (p2.isNotEmpty()) append(p2)
                if (p1.isNotEmpty()) append(p1)
            }.takeIf { it.isNotEmpty() }
            val syncNeuralBeamInputs = if (
                !deferNeural &&
                canRunFlypy14Neural &&
                expandBeamSlots &&
                beamSlots != null &&
                local != null
            ) {
                flypy14SlotCharIndex.resolveBeamInputsForRawCode(
                    rawCode = currentRawCode,
                    minSyllables = Flypy14SlotCharIndex.MIN_BEAM_SYLLABLES,
                    maxCharsPerSlot = Flypy14SlotCharIndex.EXPANDED_MAX_CHARS_PER_SLOT
                ) ?: beamInputs
            } else {
                beamInputs
            }
            val syncNeuralBeamSlots = syncNeuralBeamInputs?.slotCharLists?.takeIf {
                it.size >= Flypy14SlotCharIndex.MIN_BEAM_SYLLABLES
            }
            val syncNeuralBeamPriors = if (syncNeuralBeamSlots != null) syncNeuralBeamInputs?.slotPriors else null
            val syncNeuralBeamBridges = if (syncNeuralBeamSlots != null) syncNeuralBeamInputs?.bridgeWords else null
            val nativeRankedFlypy14 = if (!deferNeural && canRunFlypy14Neural && inCompPrefix.isEmpty() && t9PendingCommittedPrefix.isEmpty()) {
                contextReranker.rerank(
                    rimeCandidates = rawRimeCands,
                    prevPrevWord = prevPrevWord,
                    prevWord = prevWord,
                    isFixedCandidateOrder = isFixedCandidateOrder,
                    contextScorer = contextMatchScorer,
                    rimeCandidateMeta = rimeCtx.candidates,
                    neuralScorer = syncScopedFlypy14Scorer,
                    beamSlotCharLists = syncNeuralBeamSlots,
                    neuralBeamDecoder = neuralBeamDecoder,
                    beamSlotPriors = syncNeuralBeamPriors,
                    beamBridgeWords = syncNeuralBeamBridges,
                    precedingContextOverride = surroundingCtx
                )
            } else {
                baseNativeFlypy14
            }
            var pendingGraphRequest: Flypy14Decoder.AsyncGraphRequest? = null
            val localMergedFlypy14 = if (local != null && beamInputs != null) {
                val enhanced = local.merge(
                    rawCode = currentRawCode,
                    input = beamInputs,
                    context = surroundingCtx,
                    native = baseNativeFlypy14,
                    meta = rimeCtx.candidates,
                    onGraphRequest = { pendingGraphRequest = it }
                )
                contextReranker.balanceWordsAndSingleChars(enhanced, null)
            } else {
                baseNativeFlypy14
            }
            val graphVersionSnapshot = Flypy14GraphIndex.shared.snapshotVersion
            val personalVersionSnapshot = Flypy14PersonalLexicon.shared.snapshotVersion
            val allowPersonalSnapshot = allowPersonalization()
            val rerankedFlypy14 = if (!deferNeural && canRunFlypy14Neural) {
                Flypy14CandidateFusion.merge(
                    nativeRanked = baseNativeFlypy14,
                    localRanked = localMergedFlypy14,
                    neuralRanked = nativeRankedFlypy14,
                    rimeCandidateMeta = rimeCtx.candidates,
                    expectedSyllableCount = syncNeuralBeamSlots?.size ?: 0,
                    hasLocalDecoder = local != null && beamInputs != null,
                    precedingContext = neuralPrecedingCtx,
                    neuralScorer = syncScopedFlypy14Scorer,
                    beamSlotCharLists = syncNeuralBeamSlots,
                    beamSlotPriors = syncNeuralBeamPriors,
                    contextReranker = contextReranker
                )
            } else {
                localMergedFlypy14
            }
            val dynamicCands = if (inCompPrefix.isEmpty() && t9PendingCommittedPrefix.isEmpty()) {
                flypy14MixedMatcher.matchDynamicCommands(currentRawCode, nowMillis)
            } else {
                emptyList()
            }
            val rimeTextSet = rerankedFlypy14.mapTo(HashSet(rerankedFlypy14.size + dynamicCands.size)) { it.candidate.text }
            dynamicCands.forEach { rimeTextSet.add(it.text) }

            val rawCodeSnapshot = currentRawCode
            val pendingPrefixSnapshot = t9PendingCommittedPrefix
            val isExactLowerSwipe = rawCodeSnapshot.isNotEmpty() && rawCodeSnapshot.all { it in 'a'..'z' }
            val expectedFlypy14Syllables = expectedFlypySyllableCount(rawCodeSnapshot, is14Key = true)
            val personalWords = if (
                inCompPrefix.isEmpty() &&
                pendingPrefixSnapshot.isEmpty() &&
                flypy14LockedSegments.isEmpty() &&
                syllableBrowse == null &&
                !isExactLowerSwipe &&
                allowPersonalization() &&
                !isIncognito &&
                !isFixedCandidateOrder &&
                expectedFlypy14Syllables in Flypy14PersonalLexicon.MIN_WORD_LENGTH..Flypy14PersonalLexicon.MAX_WORD_LENGTH
            ) {
                Flypy14PersonalLexicon.shared.lookup(rawCodeSnapshot)
            } else {
                emptyList()
            }
            val personalWordSet = if (personalWords.isEmpty()) emptySet() else personalWords.toHashSet()
            lastFlypy14PersonalWords = personalWordSet
            val pairwiseKeySnapshot = if (inCompPrefix.isEmpty()) flypy14PairwiseKey(rawCodeSnapshot) else null
            val historySnapshot = selectionHistory
            val mixedCands = if (inCompPrefix.isEmpty() && pendingPrefixSnapshot.isEmpty() && flypy14LockedSegments.isEmpty()) {
                flypy14MixedMatcher.match(
                    rawCode = rawCodeSnapshot,
                    hasRimeChineseCandidates = rerankedFlypy14.isNotEmpty() || personalWords.isNotEmpty(),
                    existingTexts = rimeTextSet,
                    maxResults = when {
                        rerankedFlypy14.isEmpty() && personalWords.isEmpty() -> 8
                        isExactLowerSwipe -> 4
                        else -> MAX_MIXED_ENGLISH_WITH_CHINESE
                    }
                )
            } else {
                emptyList()
            }

            val flypy14AllowOffPageRecall = inCompPrefix.isEmpty() &&
                pendingPrefixSnapshot.isEmpty() &&
                flypy14LockedSegments.isEmpty() &&
                syllableBrowse == null &&
                !isExactLowerSwipe

            fun assembleFlypy14(ranked: List<CandidateContextReranker.IndexedCandidate>): Pair<List<FlypyCandidate>, IntArray> {
                val withPersonal = mergeFlypy14PersonalCandidates(
                    ranked = ranked,
                    personalWords = personalWords,
                    rimeMeta = rimeCtx.candidates,
                    rawCode = rawCodeSnapshot,
                    expectedSyllables = expectedFlypy14Syllables
                )
                val personalized = promotePick(
                    ranked = withPersonal,
                    pick = pick.takeIf { inCompPrefix.isEmpty() },
                    rawCode = rawCodeSnapshot,
                    rimeMeta = rimeCtx.candidates,
                    allowOffPageRecall = flypy14AllowOffPageRecall
                )
                val pinnedTopWord = if (
                    pick != null &&
                    inCompPrefix.isEmpty() &&
                    personalized.firstOrNull()?.candidate?.text == pick.word &&
                    withPersonal.firstOrNull()?.candidate?.text != pick.word
                ) {
                    pick.word
                } else {
                    null
                }
                val pairwiseRanked = if (pairwiseKeySnapshot != null) {
                    Flypy14PairwiseRanker.rerankIndexed(
                        ranked = personalized,
                        history = historySnapshot,
                        key = pairwiseKeySnapshot,
                        context = surroundingCtx,
                        rawCode = rawCodeSnapshot,
                        expectedSyllables = expectedFlypy14Syllables,
                        rimeMeta = rimeCtx.candidates,
                        personalWords = personalWordSet,
                        pinnedTopWord = pinnedTopWord
                    )
                } else {
                    personalized
                }
                val gatedRanked = if (isExactLowerSwipe) pairwiseRanked else gateRimeEnglishCandidates(pairwiseRanked)
                val combined = ArrayList<FlypyCandidate>(gatedRanked.size + dynamicCands.size + mixedCands.size + 1)
                val indexMap = ArrayList<Int>(gatedRanked.size + dynamicCands.size + mixedCands.size + 1)
                for (dc in dynamicCands) {
                    combined.add(dc)
                    indexMap.add(-1)
                }
                if (gatedRanked.isEmpty()) {
                    for (mc in mixedCands) {
                        combined.add(mc)
                        indexMap.add(-1)
                    }
                    if (combined.isEmpty() && pendingPrefixSnapshot.isNotEmpty()) {
                        combined.add(FlypyCandidate(text = pendingPrefixSnapshot, codeHint = ""))
                        indexMap.add(-1)
                    }
                } else {
                    appendChineseWithMixedTail(
                        ranked = gatedRanked,
                        mixedCands = mixedCands,
                        combined = combined,
                        indexMap = indexMap,
                        promoteExactLowerSwipe = isExactLowerSwipe
                    )
                }
                return combined to indexMap.toIntArray()
            }

            val (baseCombined, baseIndexArr) = assembleFlypy14(rerankedFlypy14)
            val instantDecoder = flypy14Decoder
            val instantContext = surroundingCtx?.takeIf {
                SingleCharNeuralReranker.hasUsableChineseContext(it)
            }
            val canUseInstantRanker = flypy14InstantEnabled &&
                instantDecoder != null &&
                instantContext != null &&
                allowPersonalSnapshot &&
                !isIncognito &&
                !isFixedCandidateOrder &&
                pick == null &&
                flypy14LockedSegments.isEmpty() &&
                syllableBrowse == null &&
                inCompPrefix.isEmpty() &&
                pendingPrefixSnapshot.isEmpty() &&
                personalWords.isEmpty() &&
                !isExactLowerSwipe &&
                SingleCharNeuralReranker.isEligibleRawCode(rawCodeSnapshot) &&
                !hasFlypy14PairwiseEvidence(historySnapshot, pairwiseKeySnapshot, instantContext)
            val lockedSylList = if (inCompPrefix.isEmpty()) {
                flypy14LockedSegments.map { it.lockedSyllable }
            } else {
                emptyList()
            }
            val (preShapedCombined, preShapedIndexArr) = if (canUseInstantRanker) {
                Flypy14InstantRanker.rank(
                    instantDecoder!!,
                    rawCodeSnapshot,
                    instantContext!!,
                    baseCombined,
                    baseIndexArr,
                    rimeCtx.candidates
                )
            } else {
                baseCombined to baseIndexArr
            }
            val (combined, indexArr) = if (lockedSylList.size >= 2) {
                val shaped = shapeFlypy14MultiLockCandidates(
                    candidates = preShapedCombined,
                    rimeIndexMap = preShapedIndexArr,
                    rimeMeta = rimeCtx.candidates,
                    lockedSyllables = lockedSylList
                )
                shaped.candidates to shaped.rimeIndexMap
            } else {
                preShapedCombined to preShapedIndexArr
            }
            val instantReordered = canUseInstantRanker && (
                combined.size != baseCombined.size ||
                    !indexArr.contentEquals(baseIndexArr) ||
                    combined.indices.any { combined[it].text != baseCombined[it].text }
                )
            val leadIndex = indexArr.firstOrNull() ?: -1
            val topComment = when {
                leadIndex in rimeCtx.candidates.indices -> rimeCtx.candidates[leadIndex].comment
                combined.isNotEmpty() -> flypy14SlotCharIndex.readingForCandidate(rawCodeSnapshot, combined[0].text).orEmpty()
                else -> rimeCtx.candidates.firstOrNull()?.comment.orEmpty()
            }
            val preeditStr = computeFlypy14Preedit(
                candidates = combined,
                indexArr = indexArr,
                rimeCtx = rimeCtx,
                rawCode = rawCodeSnapshot,
                pendingPrefix = pendingPrefixSnapshot
            )

            val baseSyllables = computeFlypy14BaseSyllables(
                tailCode = tailCode,
                topComment = topComment,
                leadIndex = leadIndex,
                rimeCandidates = rimeCtx.candidates,
                rankedRimeIndices = if (instantReordered || lockedSylList.size >= 2) {
                    indexArr
                } else {
                    IntArray(rerankedFlypy14.size) { rerankedFlypy14[it].originalRimeIndex }
                }
            )
            val lockCountSnapshot = flypy14LockedSegments.size
            val computedSyllables = Flypy14ReadingPolicy.reorderOptions(
                tailCode = tailCode,
                baseOptions = baseSyllables,
                rankedCandidates = combined,
                rimeIndexMap = indexArr,
                rimeMeta = rimeCtx.candidates,
                rawCode = rawCodeSnapshot,
                isFlypy14Mode = isFlypy14Mode,
                isIncognito = isIncognito,
                isFixedCandidateOrder = isFixedCandidateOrder,
                hasLockedSyllables = lockCountSnapshot > 0,
                hasPendingOrInCompPrefix = inCompPrefix.isNotEmpty() || pendingPrefixSnapshot.isNotEmpty(),
                readingResolver = { code, text -> flypy14SlotCharIndex.readingForCandidate(code, text) }
            )

            val publishedSyllables = synchronized(statePublishLock) {
                val keepFrozen = flypy14ReadingOrderFrozen &&
                    syllableBrowse == null &&
                    flypy14FrozenOptions != null &&
                    flypy14BrowseBaseSnapshot?.baseCode == rawCodeSnapshot &&
                    flypy14BrowseBaseSnapshot?.lockCount == lockCountSnapshot
                if (keepFrozen) flypy14FrozenOptions!! else computedSyllables
            }
            val readingSnap = Flypy14ReadingSnapshot(
                generation = gen,
                rawCode = rawCodeSnapshot,
                tailCode = tailCode,
                pendingPrefix = pendingPrefixSnapshot,
                hasInCompPrefix = inCompPrefix.isNotEmpty(),
                hasLockedSyllables = lockCountSnapshot > 0,
                baseOptions = baseSyllables,
                rimeMeta = rimeCtx.candidates,
                rimeHasMore = rimeCtx.hasMore
            )
            val flypy14ImmediateState = EngineState(
                preedit = preeditStr,
                rawCode = rawCodeSnapshot.ifEmpty { pendingPrefixSnapshot },
                candidates = combined,
                hasMore = rimeCtx.hasMore,
                isComposing = true,
                t9Syllables = publishedSyllables,
                lockedSyllables = lockedSylList
            )
            val refreshBrowseLocked = {
                if (syllableBrowse == null && publishedSyllables.isNotEmpty()) {
                    refreshFlypy14BrowseCacheLocked(
                        baseCode = rawCodeSnapshot,
                        lockCount = lockCountSnapshot,
                        options = publishedSyllables,
                        active = "",
                        candidates = combined,
                        indexMap = indexArr,
                        rimeMeta = rimeCtx.candidates,
                        mixedPreedit = preeditStr,
                        mixedHasMore = rimeCtx.hasMore
                    )
                }
            }
            fun publishFlypy14Immediately() {
                synchronized(statePublishLock) {
                    flypy14CandidateRimeIndexMap = indexArr
                    flypy14ReadingSnapshot = readingSnap
                    _state.value = flypy14ImmediateState
                    refreshBrowseLocked()
                }
            }
            val flypy14SilentScheduler = resolveSingleFrameScheduler(neuralAsyncDispatcher)
            val flypy14CanSilentFuse = flypy14SilentScheduler != null && singleFrameFusionWindowMs > 0L

            if (deferNeural) {
                val scorer = neuralSentenceScorer
                val beamDec = neuralBeamDecoder
                val ctxScorer = contextMatchScorer
                val fixed = isFixedCandidateOrder
                val ensureHook = ensureNeuralReady
                val hasLocal = local != null && beamInputs != null
                val expectedModelVersion = neuralModelVersion()
                val adaptiveSyllableCount = beamSlots?.size
                    ?: expectedFlypy14Syllables.takeIf { it > 0 }
                    ?: rimeCtx.candidates.firstOrNull()
                        ?.takeIf { it.isFullCoverage && LocalHanziPinyinConverter.isPureHanzi(it.text) }
                        ?.text?.length
                    ?: 0
                val adaptiveScheduler = neuralAsyncDispatcher?.let { resolveFlypy14AdaptiveScheduler(it) }
                val adaptiveDecision = if (adaptiveScheduler != null) {
                    flypy14AdaptiveInference.decide(
                        syllableCount = adaptiveSyllableCount,
                        fromKeystroke = fromFlypy14Keystroke
                    )
                } else {
                    null
                }
                val coalesceDelayMs = adaptiveDecision?.coalesceDelayMs ?: 0L
                val useSilentFrameForDefer = flypy14CanSilentFuse && coalesceDelayMs == 0L
                if (useSilentFrameForDefer) {
                    val droppedHandle = synchronized(statePublishLock) {
                        installPendingSilentFrameLocked(
                            frame = PendingSilentFrame(
                                generation = gen,
                                scheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
                                rawCode = rawCodeSnapshot,
                                state = flypy14ImmediateState,
                                indexMap = indexArr,
                                applyIndexMap = { flypy14CandidateRimeIndexMap = it },
                                onMaterializedLocked = refreshBrowseLocked
                            ),
                            onBeforeBufferLocked = {
                                flypy14ReadingSnapshot = readingSnap
                            }
                        )
                    }
                    droppedHandle?.cancel()
                } else {
                    publishFlypy14Immediately()
                }
                Flypy14Timing.immediate(gen, combined)
                val trackAdaptiveLatency =
                    adaptiveSyllableCount >= Flypy14AdaptiveInference.MIN_ADAPTIVE_SYLLABLES
                val isStillValid = {
                    neuralCoordinator.isCurrent(gen) &&
                        neuralAvailable() &&
                        neuralModelVersion() == expectedModelVersion
                }
                scheduleLatestNeuralRefinement(
                    gen = gen,
                    expectedRawCode = rawCodeSnapshot,
                    expectedContext = surroundingCtx,
                    expectedModelVersion = expectedModelVersion,
                    coalesceDelayMs = coalesceDelayMs,
                    delayedScheduler = if (adaptiveDecision?.shouldCoalesce == true) adaptiveScheduler else null,
                    latencyClock = if (trackAdaptiveLatency) flypy14AdaptiveInference.clock else null,
                    onInferenceCompleted = if (trackAdaptiveLatency) {
                        { elapsedMs -> flypy14AdaptiveInference.recordInferenceLatency(elapsedMs) }
                    } else {
                        null
                    },
                    compute = {
                        if (!isStillValid()) return@scheduleLatestNeuralRefinement null
                        if (ensureHook != null && (!NeuralRerankerBridge.isLoaded() || !flypy14SlotCharIndex.isLoaded)) {
                            runCatching { ensureHook.invoke() }
                            if (!isStillValid()) return@scheduleLatestNeuralRefinement null
                        }
                        val effectiveInputs = if (expandBeamSlots) {
                            when {
                                beamInputs != null &&
                                    beamInputs.slotCharLists.size < Flypy14SlotCharIndex.MIN_BEAM_SYLLABLES -> beamInputs
                                local == null && beamInputs != null -> beamInputs
                                else -> flypy14SlotCharIndex.resolveBeamInputsForRawCode(
                                    rawCode = rawCodeSnapshot,
                                    minSyllables = Flypy14SlotCharIndex.MIN_BEAM_SYLLABLES,
                                    maxCharsPerSlot = Flypy14SlotCharIndex.EXPANDED_MAX_CHARS_PER_SLOT
                                ) ?: beamInputs
                            }
                        } else {
                            beamInputs ?: flypy14SlotCharIndex.resolveBeamInputsForRawCode(rawCodeSnapshot)
                        }
                        val effectiveSlots = effectiveInputs?.slotCharLists?.takeIf {
                            it.size >= Flypy14SlotCharIndex.MIN_BEAM_SYLLABLES
                        }
                        val effectivePriors = if (effectiveSlots != null) effectiveInputs?.slotPriors else null
                        val effectiveBridges = if (effectiveSlots != null) effectiveInputs?.bridgeWords else null
                        if (!isStillValid()) return@scheduleLatestNeuralRefinement null
                        val scopedScorer = scorer?.let { Flypy14SeededExactScoreCache(it, isStillValid) }
                        val guardedBeamDec = beamDec?.let { Flypy14CancellableBeamDecoder(it, isStillValid) }
                        val refined = contextReranker.rerank(
                            rimeCandidates = rawRimeCands,
                            prevPrevWord = prevPrevWord,
                            prevWord = prevWord,
                            isFixedCandidateOrder = fixed,
                            contextScorer = ctxScorer,
                            rimeCandidateMeta = rimeCtx.candidates,
                            neuralScorer = scopedScorer,
                            beamSlotCharLists = effectiveSlots,
                            neuralBeamDecoder = guardedBeamDec,
                            beamSlotPriors = effectivePriors,
                            beamBridgeWords = effectiveBridges,
                            precedingContextOverride = surroundingCtx
                        )
                        if (!isStillValid()) return@scheduleLatestNeuralRefinement null
                        val fused = Flypy14CandidateFusion.merge(
                            nativeRanked = baseNativeFlypy14,
                            localRanked = localMergedFlypy14,
                            neuralRanked = refined,
                            rimeCandidateMeta = rimeCtx.candidates,
                            expectedSyllableCount = effectiveSlots?.size ?: 0,
                            hasLocalDecoder = hasLocal,
                            precedingContext = neuralPrecedingCtx,
                            neuralScorer = scopedScorer,
                            beamSlotCharLists = effectiveSlots,
                            beamSlotPriors = effectivePriors,
                            contextReranker = contextReranker
                        )
                        if (!isStillValid()) return@scheduleLatestNeuralRefinement null
                        val graphReq = pendingGraphRequest
                        val finalFused = if (
                            graphReq != null &&
                            local != null &&
                            allowPersonalization() == allowPersonalSnapshot &&
                            Flypy14GraphIndex.shared.snapshotVersion == graphVersionSnapshot &&
                            Flypy14PersonalLexicon.shared.snapshotVersion == personalVersionSnapshot
                        ) {
                            val graphResult = local.searchGraphAsync(graphReq)
                            if (
                                graphResult != null &&
                                isStillValid() &&
                                allowPersonalization() == allowPersonalSnapshot &&
                                Flypy14GraphIndex.shared.snapshotVersion == graphVersionSnapshot &&
                                Flypy14PersonalLexicon.shared.snapshotVersion == personalVersionSnapshot
                            ) {
                                Flypy14CandidateFusion.augmentWithGraphPaths(
                                    ranked = fused,
                                    graphResult = graphResult,
                                    rimeCandidateMeta = rimeCtx.candidates,
                                    expectedSyllableCount = effectiveSlots?.size ?: graphReq.input.slotCharLists.size
                                )
                            } else {
                                fused
                            }
                        } else {
                            fused
                        }
                        if (!isStillValid()) return@scheduleLatestNeuralRefinement null
                        val rawAssembled = assembleFlypy14(finalFused)
                        if (!isStillValid()) return@scheduleLatestNeuralRefinement null
                        val assembled = if (lockedSylList.size >= 2) {
                            val shaped = shapeFlypy14MultiLockCandidates(
                                candidates = rawAssembled.first,
                                rimeIndexMap = rawAssembled.second,
                                rimeMeta = rimeCtx.candidates,
                                lockedSyllables = lockedSylList
                            )
                            shaped.candidates to shaped.rimeIndexMap
                        } else {
                            rawAssembled
                        }
                        val updatedPreedit = computeFlypy14Preedit(
                            candidates = assembled.first,
                            indexArr = assembled.second,
                            rimeCtx = rimeCtx,
                            rawCode = rawCodeSnapshot,
                            pendingPrefix = pendingPrefixSnapshot
                        )
                        AsyncRefinementResult(assembled.first, assembled.second, updatedPreedit)
                    },
                    applyIndexMap = { flypy14CandidateRimeIndexMap = it }
                )
                if (useSilentFrameForDefer) {
                    armSilentFrameTimerIfPending(gen, flypy14SilentScheduler!!)
                }
            } else if (inCompPrefix.isEmpty() && pendingPrefixSnapshot.isEmpty()) {
                var scheduledP3 = false
                val armSilentForP3 = useNeural && flypy14CanSilentFuse
                if (armSilentForP3) {
                    val droppedHandle = synchronized(statePublishLock) {
                        installPendingSilentFrameLocked(
                            frame = PendingSilentFrame(
                                generation = gen,
                                scheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
                                rawCode = rawCodeSnapshot,
                                state = flypy14ImmediateState,
                                indexMap = indexArr,
                                applyIndexMap = { flypy14CandidateRimeIndexMap = it },
                                onMaterializedLocked = refreshBrowseLocked
                            ),
                            onBeforeBufferLocked = {
                                flypy14ReadingSnapshot = readingSnap
                            }
                        )
                    }
                    droppedHandle?.cancel()
                } else {
                    publishFlypy14Immediately()
                }
                Flypy14Timing.immediate(gen, combined)
                if (useNeural) {
                    val scheduledSingleChar = scheduleSingleCharRefinement(
                        gen = gen,
                        context = surroundingCtx,
                        rimeCtx = rimeCtx,
                        rawCode = rawCodeSnapshot,
                        pendingPrefix = pendingPrefixSnapshot,
                        candidates = baseCombined,
                        indices = baseIndexArr,
                        protectedPickWord = pick?.word,
                        prefetchedExpandedSnapshot = expandedSingleCharSnapshot,
                        instantReordered = instantReordered
                    ) {
                        flypy14CandidateRimeIndexMap = it
                    }
                    scheduledP3 = scheduledSingleChar || (
                        pick == null && scheduleShortPhraseRefinement(
                            gen = gen,
                            context = surroundingCtx,
                            meta = rimeCtx.candidates,
                            indices = indexArr,
                            rawCode = rawCodeSnapshot,
                            rimeCtxForPreedit = rimeCtx,
                            pendingPrefix = pendingPrefixSnapshot,
                            candidatesSnapshot = combined
                        ) {
                            flypy14CandidateRimeIndexMap = it
                        }
                    )
                }
                if (armSilentForP3) {
                    if (scheduledP3) {
                        armSilentFrameTimerIfPending(gen, flypy14SilentScheduler!!)
                    } else {
                        materializePendingSilentFrameIfAny(pinSlot0 = false)
                    }
                }
                if (!scheduledP3 &&
                    pendingGraphRequest != null &&
                    local != null &&
                    neuralAsyncDispatcher != null
                ) {
                    val graphReq = pendingGraphRequest!!
                    val adaptiveScheduler = neuralAsyncDispatcher?.let { resolveFlypy14AdaptiveScheduler(it) }
                    val shouldCoalesceGraph = adaptiveScheduler != null && fromFlypy14Keystroke
                    scheduleLatestNeuralRefinement(
                        gen = gen,
                        expectedRawCode = rawCodeSnapshot,
                        expectedContext = surroundingCtx,
                        requireNeuralAvailable = false,
                        expectedGraphVersion = graphVersionSnapshot,
                        expectedPersonalVersion = personalVersionSnapshot,
                        expectedAllowPersonalization = allowPersonalSnapshot,
                        coalesceDelayMs = if (shouldCoalesceGraph) Flypy14CandidateFusion.GRAPH_ONLY_COALESCE_DELAY_MS else 0L,
                        delayedScheduler = if (shouldCoalesceGraph) adaptiveScheduler else null,
                        compute = {
                            if (!neuralCoordinator.isCurrent(gen)) return@scheduleLatestNeuralRefinement null
                            if (Flypy14GraphIndex.shared.snapshotVersion != graphVersionSnapshot ||
                                Flypy14PersonalLexicon.shared.snapshotVersion != personalVersionSnapshot ||
                                allowPersonalization() != allowPersonalSnapshot
                            ) {
                                return@scheduleLatestNeuralRefinement null
                            }
                            val graphResult = local.searchGraphAsync(graphReq)
                                ?: return@scheduleLatestNeuralRefinement null
                            if (!neuralCoordinator.isCurrent(gen)) return@scheduleLatestNeuralRefinement null
                            if (Flypy14GraphIndex.shared.snapshotVersion != graphVersionSnapshot ||
                                Flypy14PersonalLexicon.shared.snapshotVersion != personalVersionSnapshot ||
                                allowPersonalization() != allowPersonalSnapshot
                            ) {
                                return@scheduleLatestNeuralRefinement null
                            }
                            val augmented = Flypy14CandidateFusion.augmentWithGraphPaths(
                                ranked = rerankedFlypy14,
                                graphResult = graphResult,
                                rimeCandidateMeta = rimeCtx.candidates,
                                expectedSyllableCount = graphReq.input.slotCharLists.size
                            )
                            if (augmented === rerankedFlypy14) return@scheduleLatestNeuralRefinement null
                            val assembled = assembleFlypy14(augmented)
                            if (!neuralCoordinator.isCurrent(gen)) return@scheduleLatestNeuralRefinement null
                            val updatedPreedit = computeFlypy14Preedit(
                                candidates = assembled.first,
                                indexArr = assembled.second,
                                rimeCtx = rimeCtx,
                                rawCode = rawCodeSnapshot,
                                pendingPrefix = pendingPrefixSnapshot
                            )
                            AsyncRefinementResult(assembled.first, assembled.second, updatedPreedit)
                        },
                        applyIndexMap = { flypy14CandidateRimeIndexMap = it }
                    )
                }
            } else {
                publishFlypy14Immediately()
                Flypy14Timing.immediate(gen, combined)
            }
            return
        }
        if (currentRawCode.startsWith(";")) {
            val merged = CandidateMerger.mergeCandidates(
                rawCode = currentRawCode,
                engineCandidates = emptyList(),
                normalizedSnippets = snippetsForCode(currentRawCode),
                lastCommittedText = lastCommittedText,
                nowMillis = nowMillis,
                includeBuiltInQuickSymbols = true
            )
            _state.value = EngineState(
                preedit = currentRawCode,
                rawCode = currentRawCode,
                candidates = merged,
                hasMore = false,
                isComposing = true
            )
            return
        }

        val rimeCtx = rimeBridge.getContext(currentMaxCandidates)
        fetchedCount = rimeCtx.candidates.size
        lastRimeRawPreedit = rimeCtx.preedit
        val rawEngineCands = rimeCtx.candidates.map { rc ->
            FlypyCandidate(text = rc.text, codeHint = rc.comment)
        }
        val (inCompPrefix, _) = T9PinyinHelper.splitRimePreedit(rimeCtx.preedit.ifEmpty { currentRawCode })
        lastRimeCandidatesForHistory = rimeCtx.candidates
        lastInCompPrefixEmpty = inCompPrefix.isEmpty()
        val stdBeamInputs = if (
            isFlypy26Mode &&
            inCompPrefix.isEmpty() &&
            !isIncognito &&
            allowPersonalization() &&
            !isFixedCandidateOrder &&
            neuralBeamDecoder != null
        ) {
            if (!flypy14SlotCharIndex.isLoaded) {
                triggerLazyNeuralRecoveryAsync()
            }
            flypy14SlotCharIndex.resolveBeamInputsForRawCode(currentRawCode)
        } else {
            null
        }
        val stdBeamSlots = stdBeamInputs?.slotCharLists
        val stdBeamPriors = stdBeamInputs?.slotPriors
        val stdBeamBridges = stdBeamInputs?.bridgeWords
        val useStdNeural = neuralAvailable() &&
            !isIncognito &&
            allowPersonalization() &&
            !isFixedCandidateOrder
        val canRunStdNeural = useStdNeural && inCompPrefix.isEmpty() &&
            contextReranker.isNeuralRefinementEligible(
                rimeCandidateMeta = rimeCtx.candidates,
                isFixedCandidateOrder = isFixedCandidateOrder,
                hasBeamSlots = !stdBeamSlots.isNullOrEmpty(),
                hasNeuralScorer = neuralSentenceScorer != null,
                hasNeuralBeamDecoder = isFlypy26Mode && neuralBeamDecoder != null,
                beamSlotCount = stdBeamSlots?.size ?: 0
            )
        val deferNeural = neuralAsyncDispatcher != null && canRunStdNeural
        if (!deferNeural && canRunStdNeural) {
            ensureNeuralReady?.invoke()
        }
        val rerankedStd = if (inCompPrefix.isEmpty()) {
            contextReranker.rerank(
                rimeCandidates = rawEngineCands,
                prevPrevWord = prevPrevWord,
                prevWord = prevWord,
                isFixedCandidateOrder = isFixedCandidateOrder,
                contextScorer = contextMatchScorer,
                rimeCandidateMeta = rimeCtx.candidates,
                neuralScorer = if (!useStdNeural || deferNeural) null else neuralSentenceScorer,
                beamSlotCharLists = if (!useStdNeural || deferNeural) null else stdBeamSlots,
                neuralBeamDecoder = if (!useStdNeural || deferNeural || !isFlypy26Mode) null else neuralBeamDecoder,
                beamSlotPriors = if (!useStdNeural || deferNeural) null else stdBeamPriors,
                beamBridgeWords = if (!useStdNeural || deferNeural) null else stdBeamBridges,
                precedingContextOverride = surroundingCtx
            )
        } else {
            rawEngineCands.mapIndexed { idx, c -> CandidateContextReranker.IndexedCandidate(c, idx) }
        }
        val rawCodeSnapshot = currentRawCode
        val lastCommitSnapshot = lastCommittedText
        val dynamic = CandidateMerger.dynamicCommandCandidates(rawCodeSnapshot, nowMillis)
        val stdSnippetsSnapshot = snippetsForCode(rawCodeSnapshot)
        val exactSnippetCount = CandidateMerger.exactSnippetsForCode(rawCodeSnapshot, stdSnippetsSnapshot).size

        fun assembleStd(ranked: List<CandidateContextReranker.IndexedCandidate>): Pair<List<FlypyCandidate>, IntArray> {
            val gatedRanked = gateRimeEnglishCandidates(
                promotePick(
                    ranked = ranked,
                    pick = pick.takeIf { inCompPrefix.isEmpty() },
                    rawCode = rawCodeSnapshot,
                    rimeMeta = rimeCtx.candidates
                )
            )
            val merged = CandidateMerger.mergeCandidates(
                rawCode = rawCodeSnapshot,
                engineCandidates = gatedRanked.map { it.candidate },
                normalizedSnippets = stdSnippetsSnapshot,
                lastCommittedText = lastCommitSnapshot,
                nowMillis = nowMillis,
                includeBuiltInQuickSymbols = true
            )
            val stdIndexMap = IntArray(merged.size) { -1 }
            val baseOffset = exactSnippetCount + dynamic.size
            if (gatedRanked.isNotEmpty()) {
                for (i in gatedRanked.indices) {
                    val targetSlot = baseOffset + i
                    if (targetSlot < stdIndexMap.size) {
                        stdIndexMap[targetSlot] = gatedRanked[i].originalRimeIndex
                    }
                }
            }
            return merged to stdIndexMap
        }

        val (merged, stdIndexMap) = assembleStd(rerankedStd)
        val preeditStr = rimeCtx.preedit.ifEmpty { currentRawCode }
        val stdImmediateState = EngineState(
            preedit = preeditStr,
            rawCode = rawCodeSnapshot,
            candidates = merged,
            hasMore = rimeCtx.hasMore,
            isComposing = true
        )
        val stdSchemeSnapshot = inputScheme
        val stdSilentScheduler = resolveSingleFrameScheduler(neuralAsyncDispatcher)
        val stdCanSilentFuse = stdSilentScheduler != null && singleFrameFusionWindowMs > 0L

        if (deferNeural) {
            if (stdCanSilentFuse) {
                val droppedHandle = synchronized(statePublishLock) {
                    installPendingSilentFrameLocked(
                        PendingSilentFrame(
                            generation = gen,
                            scheme = stdSchemeSnapshot,
                            rawCode = rawCodeSnapshot,
                            state = stdImmediateState,
                            indexMap = stdIndexMap,
                            applyIndexMap = { standardCandidateRimeIndexMap = it }
                        )
                    )
                }
                droppedHandle?.cancel()
            } else {
                synchronized(statePublishLock) {
                    standardCandidateRimeIndexMap = stdIndexMap
                    _state.value = stdImmediateState
                }
            }
            val scorer = neuralSentenceScorer
            val beamDec = if (isFlypy26Mode) neuralBeamDecoder else null
            val ctxScorer = contextMatchScorer
            val fixed = isFixedCandidateOrder
            val ensureHook = ensureNeuralReady
            scheduleLatestNeuralRefinement(
                gen = gen,
                expectedRawCode = rawCodeSnapshot,
                expectedContext = surroundingCtx,
                compute = {
                    if (ensureHook != null && (!NeuralRerankerBridge.isLoaded() || (isFlypy26Mode && !flypy14SlotCharIndex.isLoaded))) {
                        runCatching { ensureHook.invoke() }
                    }
                    val effectiveInputs = if (isFlypy26Mode) {
                        stdBeamInputs ?: flypy14SlotCharIndex.resolveBeamInputsForRawCode(rawCodeSnapshot)
                    } else {
                        null
                    }
                    val refined = contextReranker.rerank(
                        rimeCandidates = rawEngineCands,
                        prevPrevWord = prevPrevWord,
                        prevWord = prevWord,
                        isFixedCandidateOrder = fixed,
                        contextScorer = ctxScorer,
                        rimeCandidateMeta = rimeCtx.candidates,
                        neuralScorer = scorer,
                        beamSlotCharLists = effectiveInputs?.slotCharLists,
                        neuralBeamDecoder = beamDec,
                        beamSlotPriors = effectiveInputs?.slotPriors,
                        beamBridgeWords = effectiveInputs?.bridgeWords,
                        precedingContextOverride = surroundingCtx
                    )
                    val assembled = assembleStd(refined)
                    AsyncRefinementResult(assembled.first, assembled.second)
                },
                applyIndexMap = { standardCandidateRimeIndexMap = it }
            )
            if (stdCanSilentFuse) {
                armSilentFrameTimerIfPending(gen, stdSilentScheduler!!)
            }
        } else if (useStdNeural && inCompPrefix.isEmpty() && pick == null) {
            if (stdCanSilentFuse) {
                val droppedHandle = synchronized(statePublishLock) {
                    installPendingSilentFrameLocked(
                        PendingSilentFrame(
                            generation = gen,
                            scheme = stdSchemeSnapshot,
                            rawCode = rawCodeSnapshot,
                            state = stdImmediateState,
                            indexMap = stdIndexMap,
                            applyIndexMap = { standardCandidateRimeIndexMap = it }
                        )
                    )
                }
                droppedHandle?.cancel()
                val scheduled = scheduleShortPhraseRefinement(
                    gen = gen,
                    context = surroundingCtx,
                    meta = rimeCtx.candidates,
                    indices = stdIndexMap,
                    rawCode = rawCodeSnapshot,
                    candidatesSnapshot = merged
                ) {
                    standardCandidateRimeIndexMap = it
                }
                if (scheduled) {
                    armSilentFrameTimerIfPending(gen, stdSilentScheduler!!)
                } else {
                    materializePendingSilentFrameIfAny(pinSlot0 = false)
                }
            } else {
                synchronized(statePublishLock) {
                    standardCandidateRimeIndexMap = stdIndexMap
                    _state.value = stdImmediateState
                }
                scheduleShortPhraseRefinement(
                    gen = gen,
                    context = surroundingCtx,
                    meta = rimeCtx.candidates,
                    indices = stdIndexMap,
                    rawCode = rawCodeSnapshot,
                    candidatesSnapshot = merged
                ) {
                    standardCandidateRimeIndexMap = it
                }
            }
        } else {
            synchronized(statePublishLock) {
                standardCandidateRimeIndexMap = stdIndexMap
                _state.value = stdImmediateState
            }
        }
    }

    /**
     * Protects top Chinese slots (`#1..#4`) from `melt_eng` pure-ASCII candidates across all Rime
     * schemes when Chinese candidates are present:
     * - Curated everyday & AI/LLM English terms (`OK`, `AI`, `ChatGPT`, `Claude`, `Gemini`, `DeepSeek`, ...)
     *   are capped to [MAX_MIXED_ENGLISH_WITH_CHINESE] (2) and placed after Chinese slot #4.
     * - General non-curated English words from `en.dict.yaml` are demoted behind all Chinese candidates.
     * - Pure-English inputs (no Chinese candidates) or fixed-order mode are untouched.
     */
    private fun gateRimeEnglishCandidates(
        ranked: List<CandidateContextReranker.IndexedCandidate>
    ): List<CandidateContextReranker.IndexedCandidate> {
        if (isFixedCandidateOrder || ranked.size <= 1) return ranked
        var hasChinese = false
        var hasPureAscii = false
        for (item in ranked) {
            if (CompactEnglishLexicon.isPureAsciiEnglishCandidate(item.candidate.text)) {
                hasPureAscii = true
            } else {
                hasChinese = true
            }
            if (hasChinese && hasPureAscii) break
        }
        if (!hasChinese || !hasPureAscii) return ranked

        val chineseCands = ArrayList<CandidateContextReranker.IndexedCandidate>(ranked.size)
        val curatedEnCands = ArrayList<CandidateContextReranker.IndexedCandidate>(4)
        val generalEnCands = ArrayList<CandidateContextReranker.IndexedCandidate>(4)
        for (item in ranked) {
            val text = item.candidate.text
            if (CompactEnglishLexicon.isPureAsciiEnglishCandidate(text)) {
                if (CompactEnglishLexicon.isCuratedMixedEnglish(text)) {
                    curatedEnCands.add(item)
                } else {
                    generalEnCands.add(item)
                }
            } else {
                chineseCands.add(item)
            }
        }
        val out = ArrayList<CandidateContextReranker.IndexedCandidate>(ranked.size)
        val frontCnCount = minOf(CHINESE_LEAD_PROTECT_SLOTS, chineseCands.size)
        for (i in 0 until frontCnCount) {
            out.add(chineseCands[i])
        }
        val frontEnCount = minOf(MAX_MIXED_ENGLISH_WITH_CHINESE, curatedEnCands.size)
        for (i in 0 until frontEnCount) {
            out.add(curatedEnCands[i])
        }
        for (i in frontCnCount until chineseCands.size) {
            out.add(chineseCands[i])
        }
        for (i in frontEnCount until curatedEnCands.size) {
            out.add(curatedEnCands[i])
        }
        out.addAll(generalEnCands)
        return out
    }

    /**
     * Merges matched CN-EN mixed phrases (`卡拉OK`, `B站`, `U盘`) and curated pure-ASCII English
     * terms (`OK`, `AI`, `ChatGPT`, `DeepSeek`, `Claude`, `Gemini`) into a Chinese candidate list
     * without hijacking top Chinese positions (`#1..#4`).
     */
    private fun appendChineseWithMixedTail(
        ranked: List<CandidateContextReranker.IndexedCandidate>,
        mixedCands: List<FlypyCandidate>,
        combined: MutableList<FlypyCandidate>,
        indexMap: MutableList<Int>,
        promoteExactLowerSwipe: Boolean = false
    ) {
        if (mixedCands.isEmpty()) {
            for (item in ranked) {
                combined.add(item.candidate)
                indexMap.add(item.originalRimeIndex)
            }
            return
        }
        val cnEnMixed = ArrayList<FlypyCandidate>(mixedCands.size)
        val pureEnglish = ArrayList<FlypyCandidate>(mixedCands.size)
        for (mc in mixedCands) {
            if (mc.text.any { it.code in 0x4E00..0x9FFF }) {
                cnEnMixed.add(mc)
            } else {
                pureEnglish.add(mc)
            }
        }
        val pureEnInsertAfter = if (promoteExactLowerSwipe) {
            minOf(1, ranked.size)
        } else {
            minOf(CHINESE_LEAD_PROTECT_SLOTS, ranked.size)
        }
        val cappedPureEn = if (promoteExactLowerSwipe) {
            pureEnglish
        } else {
            pureEnglish.take(MAX_MIXED_ENGLISH_WITH_CHINESE)
        }

        var insertedCnEn = false
        var insertedPureEn = false
        for (i in ranked.indices) {
            combined.add(ranked[i].candidate)
            indexMap.add(ranked[i].originalRimeIndex)
            if (!insertedCnEn && i == 0 && cnEnMixed.isNotEmpty()) {
                for (mc in cnEnMixed) {
                    combined.add(mc)
                    indexMap.add(-1)
                }
                insertedCnEn = true
            }
            if (!insertedPureEn && i + 1 == pureEnInsertAfter && cappedPureEn.isNotEmpty()) {
                for (mc in cappedPureEn) {
                    combined.add(mc)
                    indexMap.add(-1)
                }
                insertedPureEn = true
            }
        }
        if (!insertedCnEn) {
            for (mc in cnEnMixed) {
                combined.add(mc)
                indexMap.add(-1)
            }
        }
        if (!insertedPureEn) {
            for (mc in cappedPureEn) {
                combined.add(mc)
                indexMap.add(-1)
            }
        }
    }

    private fun resolveContextPrevWords(): Pair<String?, String?> {
        val provided = contextPrevWordsProvider?.invoke()
        if (provided != null) return provided
        return null to lastCommittedText.takeIf { it.isNotBlank() }
    }

    private fun resolveSurroundingContext(): String? {
        if (isIncognito) return null
        val raw = surroundingContextProvider?.invoke()?.trimEnd()
        if (raw.isNullOrEmpty()) return null
        return raw.takeLast(CandidateContextReranker.MAX_NEURAL_CONTEXT_CHARS)
    }

    companion object {
        private val nextEngineInstanceId = AtomicLong(0L)
        private val activeEnginesLock = Any()
        private val activeEngines = ArrayList<WeakReference<RimeInputEngine>>()

        const val DEFAULT_PAGE_SIZE = 24
        const val CHINESE_LEAD_PROTECT_SLOTS = 4
        const val MAX_MIXED_ENGLISH_WITH_CHINESE = 2
        const val MAX_RIME_INPUT_LENGTH = 64
        const val SINGLE_FRAME_FUSION_WINDOW_MS = 16L
        const val NEURAL_SPACE_UNSEEN_WAIT_MS = 20L
        const val NEURAL_SPACE_SYNC_TIMEOUT_MS = NEURAL_SPACE_UNSEEN_WAIT_MS
        const val TYPING_NEURAL_THREAD_NAME = "TypeNeo-TypingNN"
        const val PREDICT_NEURAL_THREAD_NAME = "TypeNeo-PredictNN"
        private const val PERSONAL_LEXICON_FIRST_SLOT = 2
        private const val PERSONAL_LEXICON_TOP_WINDOW = 5
        private const val MAX_BOOSTED_PERSONAL_CANDIDATES = 2
        private const val LONG_PHRASE_RECALL_MIN_LENGTH = 5
        private const val LONG_PHRASE_OFF_PAGE_MIN_STRENGTH = 1.5

        private val sharedPredictNeuralDispatcher: (Runnable) -> Unit by lazy {
            createDefaultPredictNeuralAsyncDispatcher()
        }

        private fun registerActiveEngine(engine: RimeInputEngine) {
            synchronized(activeEnginesLock) {
                val iter = activeEngines.iterator()
                while (iter.hasNext()) {
                    if (iter.next().get() == null) {
                        iter.remove()
                    }
                }
                activeEngines.add(WeakReference(engine))
            }
        }

        /**
         * Called by candidate UI draw modifiers (`CandidateStrips`, `CandidatePanel`) when Frame 1
         * is painted on screen so active engines lock visible `slot0` (ADR-009 strict WYSIWYG).
         */
        fun notifyUiFrameRendered(rawCode: String, candidates: List<FlypyCandidate>) {
            if (rawCode.isEmpty() || candidates.isEmpty()) return
            val snapshot = synchronized(activeEnginesLock) {
                val alive = ArrayList<RimeInputEngine>(activeEngines.size)
                val iter = activeEngines.iterator()
                while (iter.hasNext()) {
                    val eng = iter.next().get()
                    if (eng == null) {
                        iter.remove()
                    } else {
                        alive.add(eng)
                    }
                }
                alive
            }
            for (eng in snapshot) {
                eng.onUiFrameRendered(rawCode, candidates)
            }
        }

        /**
         * Single-thread daemon executor dedicated to real-time typing neural beam decoding & reranking
         * (`TypeNeo-TypingNN`), isolated from post-commit prediction & lazy recovery (`TypeNeo-PredictNN`)
         * to prevent head-of-line blocking during fast typing.
         */
        fun createDefaultNeuralAsyncDispatcher(): (Runnable) -> Unit {
            val executor = Executors.newSingleThreadExecutor { r ->
                Thread(r, TYPING_NEURAL_THREAD_NAME).apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY + 1
                }
            }
            return ProductionNeuralAsyncDispatcher(executor)
        }

        /**
         * Dedicated background daemon executor (`TypeNeo-PredictNN`) for post-commit next-word
         * prediction and lazy neural/slot-index recovery, eliminating head-of-line blocking on
         * the real-time typing executor.
         */
        fun createDefaultPredictNeuralAsyncDispatcher(): (Runnable) -> Unit {
            val executor = Executors.newSingleThreadExecutor { r ->
                Thread(r, PREDICT_NEURAL_THREAD_NAME).apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
                }
            }
            return { task -> executor.execute(task) }
        }
    }
}

package com.typefree.ime.ime.engine

import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.SnippetEntry
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.rime.NeuralRerankerBridge
import com.typefree.rime.RimeBridge
import com.typefree.rime.RimeSessionClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

    var inputScheme: InputScheme = initialScheme
        private set

    private var normalizedSnippets: List<SnippetEntry> = emptyList()
    private var currentRawCode: String = ""
    private var currentMaxCandidates: Int = DEFAULT_PAGE_SIZE
    private data class Flypy14LockedSegment(
        val lockedCode: String,
        val origTokens: String,
        val startIndex: Int,
        val endIndex: Int,
        val lockedSyllable: String
    )

    private var t9PendingCommittedPrefix: String = ""
    private val t9LockedSegments: ArrayDeque<Pair<String, String>> = ArrayDeque()
    private val flypy14LockedSegments: ArrayDeque<Flypy14LockedSegment> = ArrayDeque()
    private var flypy14CandidateRimeIndexMap: IntArray = IntArray(0)
    private var t9CandidateRimeIndexMap: IntArray = IntArray(0)
    private var standardCandidateRimeIndexMap: IntArray = IntArray(0)
    private val statePublishLock = Any()
    private val neuralGeneration = AtomicLong(0L)
    @Volatile
    private var pendingNeuralGen: Long = -1L
    @Volatile
    private var pendingNeuralFuture: CompletableFuture<Unit>? = null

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
        if (!externalEnhancedSchemePredicate(initialScheme)) {
            applySchemeToBridge(initialScheme)
        }
    }

    fun setInputScheme(scheme: InputScheme) {
        if (externalEnhancedSchemePredicate(scheme)) {
            inputScheme = scheme
            currentRawCode = ""
            _state.value = EngineState()
            return
        }
        val targetSchema = resolveSchemaId(scheme)
        if (inputScheme == scheme && rimeBridge.activeSchemaId == targetSchema) {
            return
        }
        inputScheme = scheme
        applySchemeToBridge(scheme)
        clear()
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
            lastCommittedText = text
            contextReranker.domainHeatTracker.recordCommittedWord(text, isIncognito)
        }
    }

    override fun requestMoreCandidates(minCount: Int) {
        val target = maxOf(currentMaxCandidates, minCount)
        currentMaxCandidates = target
        rimeBridge.pageSize = target
        if (currentRawCode.isNotEmpty()) {
            syncState()
        }
    }

    override fun setIncognitoMode(incognito: Boolean) {
        isIncognito = incognito
        if (incognito) {
            contextReranker.domainHeatTracker.reset()
        }
        if (externalEnhancedSchemePredicate(inputScheme)) return
        rimeBridge.setOption("_incognito", incognito)
        rimeBridge.setOption("enable_user_dict", !incognito)
        if (currentRawCode.isNotEmpty()) {
            syncState()
        }
    }

    override fun setFixedCandidateOrder(fixedOrder: Boolean?) {
        val resolved = fixedOrder ?: false
        isFixedCandidateOrder = resolved
        if (externalEnhancedSchemePredicate(inputScheme)) return
        rimeBridge.setOption("fixed_candidate_order", resolved)
        if (currentRawCode.isNotEmpty()) {
            syncState()
        }
    }

    override fun onKey(key: KeyInput): EngineResult {
        return when (key) {
            is KeyInput.CharKey -> onCharInput(key.char, key.nowMillis)
            is KeyInput.Backspace -> onBackspace(key.nowMillis)
            KeyInput.Space -> onSpace()
            KeyInput.Enter -> onEnter()
            is KeyInput.CommaOrPeriod -> onCommaOrPeriod(key.isComma, key.commaPeriodQuickSelect)
        }
    }

    override fun select(index: Int): EngineResult {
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
                    val prefixCount = CandidateMerger.dynamicCommandCandidates(currentRawCode).size
                    index - prefixCount
                }
            }
        }
        val picked = cands.getOrNull(index) ?: return EngineResult.Consumed
        if (isFlypy14Mode) {
            if (!currentRawCode.startsWith(";")) {
                val rimeIdx = rimeIdxSnapshot
                if (rimeIdx >= 0) {
                    val committed = rimeBridge.selectCandidate(rimeIdx)
                    val afterCtx = rimeBridge.getContext(currentMaxCandidates)
                    if (committed == null && afterCtx.rawInput.isNotEmpty() && afterCtx.candidates.isNotEmpty()) {
                        flypy14LockedSegments.clear()
                        currentRawCode = afterCtx.rawInput
                        syncState()
                        return EngineResult.Consumed
                    }
                    val finalOut = t9PendingCommittedPrefix + (committed?.takeIf { it.isNotEmpty() } ?: picked.text)
                    contextReranker.domainHeatTracker.recordCommittedWord(finalOut, isIncognito)
                    clear()
                    lastCommittedText = finalOut
                    return EngineResult.Commit(finalOut, remainComposing = false)
                }
            }
            val finalOut = t9PendingCommittedPrefix + picked.text
            if (!currentRawCode.startsWith(";")) {
                flypy14MixedMatcher.recordWordSelected(picked.text, isIncognito)
                contextReranker.domainHeatTracker.recordCommittedWord(finalOut, isIncognito)
            }
            clear()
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
                    return EngineResult.Consumed
                }
                val finalOut = t9PendingCommittedPrefix + (committed?.takeIf { it.isNotEmpty() } ?: picked.text)
                contextReranker.domainHeatTracker.recordCommittedWord(finalOut, isIncognito)
                clear()
                lastCommittedText = finalOut
                return EngineResult.Commit(finalOut, remainComposing = false)
            }
            val finalOut = t9PendingCommittedPrefix + picked.text
            t9MixedMatcher.recordWordSelected(picked.text, isIncognito)
            contextReranker.domainHeatTracker.recordCommittedWord(finalOut, isIncognito)
            clear()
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
                    return EngineResult.Consumed
                }
                val finalOut = t9PendingCommittedPrefix + (committed?.takeIf { it.isNotEmpty() } ?: picked.text)
                contextReranker.domainHeatTracker.recordCommittedWord(finalOut, isIncognito)
                clear()
                lastCommittedText = finalOut
                return EngineResult.Commit(finalOut, remainComposing = false)
            }
        }
        val finalOut = t9PendingCommittedPrefix + picked.text
        clear()
        lastCommittedText = finalOut
        return EngineResult.Commit(finalOut, remainComposing = false)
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
        val cleanSyl = syllable.trim().lowercase().filter { it in 'a'..'z' }
        if (cleanSyl.isEmpty()) return EngineResult.Consumed
        val sylDigits = T9PinyinHelper.syllableToDigits(cleanSyl)
        if (sylDigits.isEmpty()) return EngineResult.Consumed

        val rimeCtx = rimeBridge.getContext(currentMaxCandidates)
        val (inCompPrefix, tailCode) = T9PinyinHelper.splitRimePreedit(rimeCtx.preedit)
        val workCode = if (inCompPrefix.isNotEmpty()) {
            t9PendingCommittedPrefix += inCompPrefix
            t9LockedSegments.clear()
            tailCode.replace(" ", "")
        } else {
            currentRawCode
        }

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
        val requestedSyllables = syllable.trim().lowercase()
            .split(' ', '\'')
            .map { part -> part.filter { it in 'a'..'z' } }
            .filter { it.isNotEmpty() }
        if (requestedSyllables.isEmpty()) return EngineResult.Consumed

        val rimeCtx = rimeBridge.getContext(currentMaxCandidates)
        val (inCompPrefix, tailCode) = T9PinyinHelper.splitRimePreedit(rimeCtx.preedit)
        val workCode = if (inCompPrefix.isNotEmpty()) {
            t9PendingCommittedPrefix += inCompPrefix
            flypy14LockedSegments.clear()
            tailCode.replace(" ", "")
        } else {
            currentRawCode
        }

        val slots = Flypy14KeyHelper.findTrailingSlotsFromFirstAmbiguous(
            workCode = workCode,
            maxSlots = requestedSyllables.size
        )
        if (slots.size < requestedSyllables.size) return EngineResult.Consumed

        val replacements = ArrayList<String>(requestedSyllables.size)
        for (i in requestedSyllables.indices) {
            val rep = Flypy14KeyHelper.resolveReplacementForSlot(requestedSyllables[i], slots[i].rawTokens)
                ?: return EngineResult.Consumed
            replacements.add(rep)
        }

        val firstSlot = slots.first()
        val lastSlot = slots[requestedSyllables.lastIndex]
        val rawPrefix = workCode.substring(0, firstSlot.startIndex)
        val normalizedPrefix = if (rawPrefix.isNotEmpty() && !rawPrefix.endsWith('\'')) {
            "$rawPrefix'"
        } else {
            rawPrefix
        }
        val rawSuffix = workCode.substring(lastSlot.endIndexExclusive).trimStart('\'')
        val newSegments = ArrayList<Flypy14LockedSegment>(requestedSyllables.size)
        val rebuilt = buildString {
            append(normalizedPrefix)
            for (i in requestedSyllables.indices) {
                if (i > 0) append('\'')
                val segStart = length
                append(replacements[i])
                val segEnd = length
                newSegments.add(
                    Flypy14LockedSegment(
                        lockedCode = replacements[i],
                        origTokens = slots[i].rawTokens,
                        startIndex = segStart,
                        endIndex = segEnd,
                        lockedSyllable = requestedSyllables[i]
                    )
                )
            }
            if (rawSuffix.isNotEmpty()) {
                append('\'')
                append(rawSuffix)
            }
        }

        for (seg in newSegments) {
            flypy14LockedSegments.addLast(seg)
        }
        currentRawCode = rebuilt
        rimeBridge.clearComposition()
        rimeBridge.processKeyText(rebuilt)
        syncState(nowMillis)
        return EngineResult.Consumed
    }

    /**
     * Unlocks locked 14-key Pinyin syllables from the end back to [index] (inclusive), restoring their
     * ambiguous tokens so the user can re-pick any locked syllable in a multi-character phrase.
     */
    fun unlockFlypy14SyllableAt(index: Int, nowMillis: Long = System.currentTimeMillis()): EngineResult {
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
        return EngineResult.Consumed
    }

    override fun clear() {
        neuralGeneration.incrementAndGet()
        pendingNeuralGen = -1L
        pendingNeuralFuture = null
        val wasComposing = currentRawCode.isNotEmpty() || t9PendingCommittedPrefix.isNotEmpty()
        currentRawCode = ""
        t9PendingCommittedPrefix = ""
        t9LockedSegments.clear()
        flypy14LockedSegments.clear()
        synchronized(statePublishLock) {
            flypy14CandidateRimeIndexMap = IntArray(0)
            t9CandidateRimeIndexMap = IntArray(0)
            standardCandidateRimeIndexMap = IntArray(0)
        }
        currentMaxCandidates = DEFAULT_PAGE_SIZE
        if (!externalEnhancedSchemePredicate(inputScheme) || wasComposing) {
            rimeBridge.pageSize = DEFAULT_PAGE_SIZE
            rimeBridge.clearComposition()
        }
        _state.value = EngineState()
    }

    private fun awaitPendingNeuralIfMatching(timeoutMs: Long = NEURAL_SPACE_SYNC_TIMEOUT_MS) {
        val currentGen = neuralGeneration.get()
        val future = pendingNeuralFuture
        if (future != null && pendingNeuralGen == currentGen && !future.isDone) {
            runCatching { future.get(timeoutMs, TimeUnit.MILLISECONDS) }
        }
    }

    override fun flush(): String {
        if (currentRawCode.isEmpty() && t9PendingCommittedPrefix.isEmpty()) return ""
        awaitPendingNeuralIfMatching()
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
                        clear()
                        lastCommittedText = full
                        return full
                    }
                } else if (firstRimeIdx > 0) {
                    val committed = rimeBridge.selectCandidate(firstRimeIdx)
                    val full = prefix + (committed?.takeIf { it.isNotEmpty() } ?: cands.first().text)
                    contextReranker.domainHeatTracker.recordCommittedWord(full, isIncognito)
                    clear()
                    lastCommittedText = full
                    return full
                }
            }
            val firstText = prefix + cands.first().text
            contextReranker.domainHeatTracker.recordCommittedWord(firstText, isIncognito)
            clear()
            lastCommittedText = firstText
            return firstText
        }
        val raw = prefix + currentRawCode
        clear()
        lastCommittedText = raw
        return raw
    }

    private fun onCharInput(ch: Char, nowMillis: Long): EngineResult {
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
                    currentRawCode += '\''
                    rimeBridge.processKey('\''.code, 0)
                }
                currentRawCode += ch
                rimeBridge.processKey(ch.code, 0)
                val autoCommit = rimeBridge.getCommit()
                if (!autoCommit.isNullOrEmpty()) {
                    val afterCtx = rimeBridge.getContext(currentMaxCandidates)
                    if (afterCtx.rawInput.isEmpty()) {
                        val full = t9PendingCommittedPrefix + autoCommit
                        clear()
                        lastCommittedText = full
                        return EngineResult.Commit(full, remainComposing = false)
                    }
                }
                syncState(nowMillis)
                return EngineResult.Consumed
            }
            val pushed = flush()
            val out = pushed + ch
            if (out.isNotBlank()) {
                lastCommittedText = out
            }
            return EngineResult.Commit(out, remainComposing = false)
        }

        // 14-key Xiaohe Shuangpin mode: supports `;q` quick symbols, `;f` repeat commit,
        // ambiguous tap tokens (Q E T U O A D G J Z C B), exact lowercase swipe/solo letters (a-z),
        // delimiter `'`, and mixed CN-EN / English matching.
        if (isFlypy14Mode) {
            if (ch == ';' || ch == '；') {
                return when {
                    currentRawCode.isEmpty() -> {
                        currentRawCode = ";"
                        rimeBridge.clearComposition()
                        syncState(nowMillis)
                        EngineResult.Consumed
                    }
                    currentRawCode == ";" -> {
                        val semiSecond = _state.value.candidates.getOrNull(1)?.text ?: "；"
                        clear()
                        lastCommittedText = semiSecond
                        EngineResult.Commit(semiSecond, remainComposing = false)
                    }
                    _state.value.candidates.size >= 2 -> select(1)
                    else -> {
                        val pushed = flush()
                        val out = pushed + '；'
                        lastCommittedText = out
                        EngineResult.Commit(out, remainComposing = false)
                    }
                }
            }
            if (currentRawCode.startsWith(";")) {
                if (Flypy14KeyHelper.isFlypy14InputChar(ch)) {
                    if (currentRawCode.length >= 6) {
                        val pushed = flush()
                        val follow = onCharInput(ch, nowMillis)
                        return mergePushedWithFollowUp(pushed, follow)
                    }
                    currentRawCode += ch
                    syncState(nowMillis)
                    return EngineResult.Consumed
                }
                if (currentRawCode.length == 1) {
                    val prefixCh = currentRawCode[0]
                    clear()
                    val out = "$prefixCh$ch"
                    lastCommittedText = out
                    return EngineResult.Commit(out, remainComposing = false)
                }
                val pushed = flush()
                val out = pushed + ch
                if (out.isNotBlank()) lastCommittedText = out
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
                    currentRawCode += '\''
                    rimeBridge.processKey('\''.code, 0)
                }
                currentRawCode += ch
                rimeBridge.processKey(ch.code, 0)
                val autoCommit = rimeBridge.getCommit()
                if (!autoCommit.isNullOrEmpty()) {
                    val afterCtx = rimeBridge.getContext(currentMaxCandidates)
                    if (afterCtx.rawInput.isEmpty()) {
                        val full = t9PendingCommittedPrefix + autoCommit
                        clear()
                        lastCommittedText = full
                        return EngineResult.Commit(full, remainComposing = false)
                    }
                }
                syncState(nowMillis)
                return EngineResult.Consumed
            }
            val pushed = flush()
            val out = pushed + ch
            if (out.isNotBlank()) {
                lastCommittedText = out
            }
            return EngineResult.Commit(out, remainComposing = false)
        }

        // 1. Semicolon (`;` / `；`) — Quick-symbol prefix when idle, secondary select (`分号次选`) when composing
        if (ch == ';' || ch == '；') {
            return when {
                currentRawCode.isEmpty() -> {
                    currentRawCode = ";"
                    rimeBridge.clearComposition()
                    syncState(nowMillis)
                    EngineResult.Consumed
                }
                currentRawCode == ";" -> {
                    val semiSecond = _state.value.candidates.getOrNull(1)?.text ?: "；"
                    clear()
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
            return EngineResult.Commit(out, remainComposing = false)
        }

        // 3. Semicolon quick symbols (`;q -> ：“`, `;w -> ？`), `;f` repeat, and `;xx` custom snippets
        if (currentRawCode.startsWith(";")) {
            if (ch !in 'a'..'z') {
                val pushed = flush()
                val out = pushed + ch
                if (out.isNotBlank()) lastCommittedText = out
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
                normalizedSnippets = emptyList(),
                lastCommittedText = lastCommittedText,
                nowMillis = nowMillis,
                includeBuiltInQuickSymbols = true
            )
            return when {
                nextCands.size == 1 -> {
                    val committed = nextCands[0].text
                    clear()
                    lastCommittedText = committed
                    EngineResult.Commit(committed, remainComposing = false)
                }
                nextCands.isEmpty() -> {
                    if (currentRawCode == ";") {
                        clear()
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
                    EngineResult.Consumed
                }
            }
        }

        // 4. Standard Rime input (`a-z` and syllable separator `'`)
        if (ch in 'a'..'z' || (ch == '\'' && currentRawCode.isNotEmpty())) {
            if (currentRawCode.length >= MAX_RIME_INPUT_LENGTH) {
                return EngineResult.Consumed
            }
            currentRawCode += ch
            rimeBridge.processKey(ch.code, 0)
            val autoCommit = rimeBridge.getCommit()
            if (!autoCommit.isNullOrEmpty()) {
                val afterCtx = rimeBridge.getContext(currentMaxCandidates)
                if (afterCtx.rawInput.isEmpty()) {
                    clear()
                    lastCommittedText = autoCommit
                    return EngineResult.Commit(autoCommit, remainComposing = false)
                }
            }
            syncState(nowMillis)
            return EngineResult.Consumed
        }

        // 5. Other characters: flush active candidate + commit character directly
        val pushed = flush()
        val out = pushed + ch
        if (out.isNotBlank()) {
            lastCommittedText = out
        }
        return EngineResult.Commit(out, remainComposing = false)
    }

    private fun onBackspace(nowMillis: Long): EngineResult {
        if (currentRawCode.isEmpty() && t9PendingCommittedPrefix.isEmpty()) return EngineResult.PassThrough
        if (currentRawCode.startsWith(";")) {
            currentRawCode = currentRawCode.dropLast(1)
            if (currentRawCode.isEmpty()) {
                clear()
            } else {
                syncState(nowMillis)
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
            clear()
        } else {
            currentRawCode = nextRaw
            syncState(nowMillis)
        }
        return EngineResult.Consumed
    }

    private fun onT9Backspace(nowMillis: Long): EngineResult {
        if (currentRawCode.isEmpty()) {
            if (t9PendingCommittedPrefix.isNotEmpty()) {
                t9PendingCommittedPrefix = t9PendingCommittedPrefix.dropLast(1)
                if (t9PendingCommittedPrefix.isEmpty()) {
                    clear()
                } else {
                    syncState(nowMillis)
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
            syncState(nowMillis)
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
        if (nextRaw.isEmpty() && afterCtx.preedit.isEmpty()) {
            if (t9PendingCommittedPrefix.isNotEmpty()) {
                currentRawCode = ""
                syncState(nowMillis)
            } else {
                clear()
            }
        } else {
            currentRawCode = nextRaw
            syncState(nowMillis)
        }
        return EngineResult.Consumed
    }

    private fun onSpace(): EngineResult {
        if (currentRawCode.isEmpty() && t9PendingCommittedPrefix.isEmpty()) return EngineResult.PassThrough
        awaitPendingNeuralIfMatching()
        val cands = _state.value.candidates
        return if (cands.isNotEmpty()) {
            select(0)
        } else if (t9PendingCommittedPrefix.isNotEmpty()) {
            val text = flush()
            EngineResult.Commit(text, remainComposing = false)
        } else {
            clear()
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
        clear()
        lastCommittedText = raw
        return EngineResult.Commit(raw, remainComposing = false)
    }

    private fun onCommaOrPeriod(isComma: Boolean, commaPeriodQuickSelect: Boolean): EngineResult {
        val cnPunct = if (isComma) "，" else "。"
        if (currentRawCode.isEmpty()) {
            lastCommittedText = cnPunct
            return EngineResult.Commit(cnPunct, remainComposing = false)
        }

        val cands = _state.value.candidates
        if (cands.isEmpty()) {
            clear()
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
        val dispatcher = neuralAsyncDispatcher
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

    private fun scheduleLatestNeuralRefinement(
        gen: Long,
        compute: () -> Pair<List<FlypyCandidate>, IntArray>?,
        applyIndexMap: (IntArray) -> Unit
    ) {
        val dispatcher = neuralAsyncDispatcher ?: return
        val future = CompletableFuture<Unit>()
        pendingNeuralGen = gen
        pendingNeuralFuture = future
        dispatcher.invoke(
            Runnable {
                try {
                    if (neuralGeneration.get() != gen) return@Runnable
                    val t0 = System.nanoTime()
                    val updated = compute() ?: return@Runnable
                    val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
                    var published = false
                    synchronized(statePublishLock) {
                        if (neuralGeneration.get() == gen) {
                            applyIndexMap(updated.second)
                            _state.value = _state.value.copy(candidates = updated.first)
                            published = true
                        }
                    }
                    if (published) {
                        val topText = updated.first.firstOrNull()?.text.orEmpty()
                        val prevDiag = neuralDiagnostics
                        neuralDiagnostics = prevDiag.copy(
                            beamSuccessCount = prevDiag.beamSuccessCount + 1,
                            lastBeamLatencyMs = elapsedMs,
                            lastBeamTopText = topText,
                            lastStatusNote = "ok"
                        )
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
                    future.complete(Unit)
                }
            }
        )
    }

    fun syncState(nowMillis: Long = System.currentTimeMillis()) {
        val gen = neuralGeneration.incrementAndGet()
        pendingNeuralGen = -1L
        pendingNeuralFuture = null
        if (currentRawCode.isEmpty() && t9PendingCommittedPrefix.isEmpty()) {
            _state.value = EngineState()
            return
        }
        if (isT9Mode) {
            val rimeCtx = if (currentRawCode.isNotEmpty()) {
                rimeBridge.getContext(currentMaxCandidates)
            } else {
                com.typefree.rime.RimeContextSnapshot()
            }
            val topComment = rimeCtx.candidates.firstOrNull()?.comment.orEmpty()
            val (inCompPrefix, tailCodeRaw) = T9PinyinHelper.splitRimePreedit(
                rimeCtx.preedit.ifEmpty { currentRawCode }
            )
            val tailCode = tailCodeRaw.replace(" ", "")

            val rawRimeCands = rimeCtx.candidates.map { rc ->
                // Keep T9 top candidate chips crisp (spelling hints are rendered in the floating preedit capsule)
                FlypyCandidate(text = rc.text, codeHint = "")
            }
            val (prevPrevWord, prevWord) = resolveContextPrevWords()
            val canRunT9Neural = inCompPrefix.isEmpty() &&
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
                    neuralScorer = if (deferNeural) null else neuralSentenceScorer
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
                    maxResults = if (rerankedT9.isEmpty()) 8 else 4
                )
            } else {
                emptyList()
            }

            fun assembleT9(ranked: List<CandidateContextReranker.IndexedCandidate>): Pair<List<FlypyCandidate>, IntArray> {
                val combined = ArrayList<FlypyCandidate>(ranked.size + mixedCands.size + 1)
                val indexMap = ArrayList<Int>(ranked.size + mixedCands.size + 1)
                if (ranked.isEmpty()) {
                    for (mc in mixedCands) {
                        combined.add(mc)
                        indexMap.add(-1)
                    }
                    if (combined.isEmpty() && t9PendingCommittedPrefix.isNotEmpty()) {
                        combined.add(FlypyCandidate(text = t9PendingCommittedPrefix, codeHint = ""))
                        indexMap.add(-1)
                    }
                } else {
                    combined.add(ranked[0].candidate)
                    indexMap.add(ranked[0].originalRimeIndex)
                    for (mc in mixedCands) {
                        combined.add(mc)
                        indexMap.add(-1)
                    }
                    for (i in 1 until ranked.size) {
                        combined.add(ranked[i].candidate)
                        indexMap.add(ranked[i].originalRimeIndex)
                    }
                }
                return combined to indexMap.toIntArray()
            }

            val (combined, indexArr) = assembleT9(rerankedT9)
            synchronized(statePublishLock) {
                t9CandidateRimeIndexMap = indexArr
            }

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

            _state.value = EngineState(
                preedit = preeditStr,
                rawCode = currentRawCode.ifEmpty { t9PendingCommittedPrefix },
                candidates = combined,
                hasMore = rimeCtx.hasMore,
                isComposing = true,
                t9Syllables = syllables
            )
            if (deferNeural) {
                val scorer = neuralSentenceScorer
                val ctxScorer = contextMatchScorer
                val fixed = isFixedCandidateOrder
                scheduleLatestNeuralRefinement(
                    gen = gen,
                    compute = {
                        val refined = contextReranker.rerank(
                            rimeCandidates = rawRimeCands,
                            prevPrevWord = prevPrevWord,
                            prevWord = prevWord,
                            isFixedCandidateOrder = fixed,
                            contextScorer = ctxScorer,
                            rimeCandidateMeta = rimeCtx.candidates,
                            neuralScorer = scorer
                        )
                        assembleT9(refined)
                    },
                    applyIndexMap = { t9CandidateRimeIndexMap = it }
                )
            }
            return
        }
        if (isFlypy14Mode) {
            if (currentRawCode.startsWith(";")) {
                val merged = flypy14MixedMatcher.matchPrefixedSnippets(
                    prefixedCode = currentRawCode,
                    normalizedSnippets = emptyList(),
                    lastCommittedText = lastCommittedText,
                    nowMillis = nowMillis
                )
                synchronized(statePublishLock) {
                    flypy14CandidateRimeIndexMap = IntArray(merged.size) { -1 }
                }
                _state.value = EngineState(
                    preedit = currentRawCode,
                    rawCode = currentRawCode,
                    candidates = merged,
                    hasMore = false,
                    isComposing = true
                )
                return
            }

            val rimeCtx = if (currentRawCode.isNotEmpty()) {
                rimeBridge.getContext(currentMaxCandidates)
            } else {
                com.typefree.rime.RimeContextSnapshot()
            }
            val topComment = rimeCtx.candidates.firstOrNull()?.comment.orEmpty()
            val (inCompPrefix, tailCodeRaw) = T9PinyinHelper.splitRimePreedit(
                rimeCtx.preedit.ifEmpty { currentRawCode }
            )
            val tailCode = tailCodeRaw.replace(" ", "")

            val rawRimeCands = rimeCtx.candidates.map { rc ->
                FlypyCandidate(text = rc.text, codeHint = "")
            }
            val (prevPrevWord, prevWord) = resolveContextPrevWords()
            val beamInputs = if (
                inCompPrefix.isEmpty() &&
                t9PendingCommittedPrefix.isEmpty() &&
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
            val beamSlots = beamInputs?.slotCharLists
            val beamPriors = beamInputs?.slotPriors
            val beamBridges = beamInputs?.bridgeWords
            val canRunFlypy14Neural = inCompPrefix.isEmpty() &&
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
            val rerankedFlypy14 = if (inCompPrefix.isEmpty() && t9PendingCommittedPrefix.isEmpty()) {
                contextReranker.rerank(
                    rimeCandidates = rawRimeCands,
                    prevPrevWord = prevPrevWord,
                    prevWord = prevWord,
                    isFixedCandidateOrder = isFixedCandidateOrder,
                    contextScorer = contextMatchScorer,
                    rimeCandidateMeta = rimeCtx.candidates,
                    neuralScorer = if (deferNeural) null else neuralSentenceScorer,
                    beamSlotCharLists = if (deferNeural) null else beamSlots,
                    neuralBeamDecoder = if (deferNeural) null else neuralBeamDecoder,
                    beamSlotPriors = if (deferNeural) null else beamPriors,
                    beamBridgeWords = if (deferNeural) null else beamBridges
                )
            } else {
                rawRimeCands.mapIndexed { idx, c -> CandidateContextReranker.IndexedCandidate(c, idx) }
            }
            val dynamicCands = if (inCompPrefix.isEmpty() && t9PendingCommittedPrefix.isEmpty()) {
                flypy14MixedMatcher.matchDynamicCommands(currentRawCode, nowMillis)
            } else {
                emptyList()
            }
            val rimeTextSet = rerankedFlypy14.mapTo(HashSet(rerankedFlypy14.size + dynamicCands.size)) { it.candidate.text }
            dynamicCands.forEach { rimeTextSet.add(it.text) }

            val mixedCands = if (inCompPrefix.isEmpty() && t9PendingCommittedPrefix.isEmpty() && flypy14LockedSegments.isEmpty()) {
                flypy14MixedMatcher.match(
                    rawCode = currentRawCode,
                    hasRimeChineseCandidates = rerankedFlypy14.isNotEmpty(),
                    existingTexts = rimeTextSet,
                    maxResults = if (rerankedFlypy14.isEmpty()) 8 else 4
                )
            } else {
                emptyList()
            }

            fun assembleFlypy14(ranked: List<CandidateContextReranker.IndexedCandidate>): Pair<List<FlypyCandidate>, IntArray> {
                val combined = ArrayList<FlypyCandidate>(ranked.size + dynamicCands.size + mixedCands.size + 1)
                val indexMap = ArrayList<Int>(ranked.size + dynamicCands.size + mixedCands.size + 1)
                for (dc in dynamicCands) {
                    combined.add(dc)
                    indexMap.add(-1)
                }
                if (ranked.isEmpty()) {
                    for (mc in mixedCands) {
                        combined.add(mc)
                        indexMap.add(-1)
                    }
                    if (combined.isEmpty() && t9PendingCommittedPrefix.isNotEmpty()) {
                        combined.add(FlypyCandidate(text = t9PendingCommittedPrefix, codeHint = ""))
                        indexMap.add(-1)
                    }
                } else {
                    combined.add(ranked[0].candidate)
                    indexMap.add(ranked[0].originalRimeIndex)
                    for (mc in mixedCands) {
                        combined.add(mc)
                        indexMap.add(-1)
                    }
                    for (i in 1 until ranked.size) {
                        combined.add(ranked[i].candidate)
                        indexMap.add(ranked[i].originalRimeIndex)
                    }
                }
                return combined to indexMap.toIntArray()
            }

            val (combined, indexArr) = assembleFlypy14(rerankedFlypy14)
            synchronized(statePublishLock) {
                flypy14CandidateRimeIndexMap = indexArr
            }

            val preeditStr = Flypy14KeyHelper.formatFlypy14Preedit(
                rimePreedit = rimeCtx.preedit.ifEmpty { currentRawCode },
                topCandidateComment = topComment,
                pendingCommittedPrefix = t9PendingCommittedPrefix
            ).ifEmpty { currentRawCode }

            val trailingSlots = Flypy14KeyHelper.findTrailingSlotsFromFirstAmbiguous(tailCode, maxSlots = 3)
            val slot = trailingSlots.firstOrNull()
            val commentSyllables = topComment.trim().split(' ').filter { it.isNotBlank() }
            val preferredSyl = if (slot != null) commentSyllables.getOrNull(slot.syllableIndex) else null
            val syllables = if (slot != null) {
                val rankedComments = ArrayList<String>(rerankedFlypy14.size.coerceAtMost(24))
                for (ic in rerankedFlypy14) {
                    val origIdx = ic.originalRimeIndex
                    if (origIdx in rimeCtx.candidates.indices) {
                        val c = rimeCtx.candidates[origIdx].comment
                        if (c.isNotBlank()) {
                            rankedComments.add(c)
                            if (rankedComments.size >= 24) break
                        }
                    }
                }
                val attestedPairs = if (trailingSlots.size >= 2 &&
                    trailingSlots[0].rawTokens.length == 2 &&
                    trailingSlots[1].rawTokens.length == 2
                ) {
                    flypy14SlotCharIndex.topPinyinPairsForSlotPair(
                        trailingSlots[0].rawTokens[0],
                        trailingSlots[0].rawTokens[1],
                        trailingSlots[1].rawTokens[0],
                        trailingSlots[1].rawTokens[1]
                    )
                } else {
                    emptyList()
                }
                Flypy14KeyHelper.matchSyllableCombinations(
                    tailCode = tailCode,
                    candidateComments = rankedComments,
                    attestedTwoSyllablePairs = attestedPairs,
                    preferredSyllable = preferredSyl
                )
            } else {
                emptyList()
            }
            val lockedSylList = if (inCompPrefix.isEmpty()) {
                flypy14LockedSegments.map { it.lockedSyllable }
            } else {
                emptyList()
            }

            _state.value = EngineState(
                preedit = preeditStr,
                rawCode = currentRawCode.ifEmpty { t9PendingCommittedPrefix },
                candidates = combined,
                hasMore = rimeCtx.hasMore,
                isComposing = true,
                t9Syllables = syllables,
                lockedSyllables = lockedSylList
            )
            if (deferNeural) {
                val scorer = neuralSentenceScorer
                val beamDec = neuralBeamDecoder
                val ctxScorer = contextMatchScorer
                val fixed = isFixedCandidateOrder
                val ensureHook = ensureNeuralReady
                val rawCodeForBeam = currentRawCode
                scheduleLatestNeuralRefinement(
                    gen = gen,
                    compute = {
                        if (ensureHook != null && (!NeuralRerankerBridge.isLoaded() || !flypy14SlotCharIndex.isLoaded)) {
                            runCatching { ensureHook.invoke() }
                        }
                        val effectiveInputs = beamInputs
                            ?: flypy14SlotCharIndex.resolveBeamInputsForRawCode(rawCodeForBeam)
                        val refined = contextReranker.rerank(
                            rimeCandidates = rawRimeCands,
                            prevPrevWord = prevPrevWord,
                            prevWord = prevWord,
                            isFixedCandidateOrder = fixed,
                            contextScorer = ctxScorer,
                            rimeCandidateMeta = rimeCtx.candidates,
                            neuralScorer = scorer,
                            beamSlotCharLists = effectiveInputs?.slotCharLists,
                            neuralBeamDecoder = beamDec,
                            beamSlotPriors = effectiveInputs?.slotPriors,
                            beamBridgeWords = effectiveInputs?.bridgeWords
                        )
                        assembleFlypy14(refined)
                    },
                    applyIndexMap = { flypy14CandidateRimeIndexMap = it }
                )
            }
            return
        }
        if (currentRawCode.startsWith(";")) {
            val merged = CandidateMerger.mergeCandidates(
                rawCode = currentRawCode,
                engineCandidates = emptyList(),
                normalizedSnippets = emptyList(),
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
        val rawEngineCands = rimeCtx.candidates.map { rc ->
            FlypyCandidate(text = rc.text, codeHint = rc.comment)
        }
        val (inCompPrefix, _) = T9PinyinHelper.splitRimePreedit(rimeCtx.preedit.ifEmpty { currentRawCode })
        val (prevPrevWord, prevWord) = resolveContextPrevWords()
        val stdBeamInputs = if (
            isFlypy26Mode &&
            inCompPrefix.isEmpty() &&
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
        val canRunStdNeural = inCompPrefix.isEmpty() &&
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
                neuralScorer = if (deferNeural) null else neuralSentenceScorer,
                beamSlotCharLists = if (deferNeural) null else stdBeamSlots,
                neuralBeamDecoder = if (deferNeural || !isFlypy26Mode) null else neuralBeamDecoder,
                beamSlotPriors = if (deferNeural) null else stdBeamPriors,
                beamBridgeWords = if (deferNeural) null else stdBeamBridges
            )
        } else {
            rawEngineCands.mapIndexed { idx, c -> CandidateContextReranker.IndexedCandidate(c, idx) }
        }
        val rawCodeSnapshot = currentRawCode
        val lastCommitSnapshot = lastCommittedText
        val dynamic = CandidateMerger.dynamicCommandCandidates(rawCodeSnapshot, nowMillis)

        fun assembleStd(ranked: List<CandidateContextReranker.IndexedCandidate>): Pair<List<FlypyCandidate>, IntArray> {
            val merged = CandidateMerger.mergeCandidates(
                rawCode = rawCodeSnapshot,
                engineCandidates = ranked.map { it.candidate },
                normalizedSnippets = emptyList(),
                lastCommittedText = lastCommitSnapshot,
                nowMillis = nowMillis,
                includeBuiltInQuickSymbols = true
            )
            val stdIndexMap = IntArray(merged.size) { -1 }
            val baseOffset = dynamic.size
            if (ranked.isNotEmpty()) {
                for (i in ranked.indices) {
                    val targetSlot = baseOffset + i
                    if (targetSlot < stdIndexMap.size) {
                        stdIndexMap[targetSlot] = ranked[i].originalRimeIndex
                    }
                }
            }
            return merged to stdIndexMap
        }

        val (merged, stdIndexMap) = assembleStd(rerankedStd)
        synchronized(statePublishLock) {
            standardCandidateRimeIndexMap = stdIndexMap
        }
        val preeditStr = rimeCtx.preedit.ifEmpty { currentRawCode }
        _state.value = EngineState(
            preedit = preeditStr,
            rawCode = currentRawCode,
            candidates = merged,
            hasMore = rimeCtx.hasMore,
            isComposing = true
        )
        if (deferNeural) {
            val scorer = neuralSentenceScorer
            val beamDec = if (isFlypy26Mode) neuralBeamDecoder else null
            val ctxScorer = contextMatchScorer
            val fixed = isFixedCandidateOrder
            val ensureHook = ensureNeuralReady
            scheduleLatestNeuralRefinement(
                gen = gen,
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
                        beamBridgeWords = effectiveInputs?.bridgeWords
                    )
                    assembleStd(refined)
                },
                applyIndexMap = { standardCandidateRimeIndexMap = it }
            )
        }
    }

    private fun resolveContextPrevWords(): Pair<String?, String?> {
        val provided = contextPrevWordsProvider?.invoke()
        if (provided != null) return provided
        return null to lastCommittedText.takeIf { it.isNotBlank() }
    }

    companion object {
        const val DEFAULT_PAGE_SIZE = 10
        const val MAX_RIME_INPUT_LENGTH = 64
        const val NEURAL_SPACE_SYNC_TIMEOUT_MS = 45L

        /**
         * Single-thread daemon executor dedicated to background neural beam decoding & reranking,
         * preventing any main-thread stutter during fast 14-key / T9 typing.
         */
        fun createDefaultNeuralAsyncDispatcher(): (Runnable) -> Unit {
            val executor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "TypeNeo-NeuralBeam").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY + 1
                }
            }
            return { task -> executor.execute(task) }
        }
    }
}

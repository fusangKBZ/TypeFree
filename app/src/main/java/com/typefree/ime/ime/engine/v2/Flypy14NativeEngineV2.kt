package com.typefree.ime.ime.engine.v2

import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.SnippetEntry
import com.typefree.ime.ime.engine.*
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.ime.ime.v2.*
import com.typefree.imecore.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Standalone zero-Rime Engine v2 controller (ADR-002 / ADR-009):
 * Pass-1 `<3ms` native decode, 16ms single-frame silent L1 neural fusion, strict WYSIWYG Space
 * (`slot0Pinned`), async Qwen3.5 L2 slot-1 arbitration, optional default-OFF cloud fallback, and
 * closed-loop [UnifiedUserMemory] / [TouchSpatialCalibrator] / [SessionCacheContextExtractor] /
 * [LocalReplayCollector] wiring.
 */
class Flypy14NativeEngineV2(
    private val gateway: V2NativeGateway = TypeNeoV2BridgeGateway,
    initialScheme: InputScheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14,
    val userMemory: UnifiedUserMemory? = null,
    val sessionCacheExtractor: SessionCacheContextExtractor = SessionCacheContextExtractor(),
    val spatialCalibrator: TouchSpatialCalibrator = TouchSpatialCalibrator(),
    val replayCollector: LocalReplayCollector? = null,
    val l2Arbiter: L2ArbiterCoordinator? = null,
    private val cloudProviderProvider: () -> CloudCandidateProvider = { NoOpCloudCandidateProvider },
    private val scope: CoroutineScope? = null,
    private val typingNeuralDispatcher: ((Runnable) -> Unit)? = RimeInputEngine.createDefaultNeuralAsyncDispatcher(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    @Volatile internal var singleFrameFusionWindowMs: Long = RimeInputEngine.SINGLE_FRAME_FUSION_WINDOW_MS,
    @Volatile internal var spaceUnseenWaitMs: Long = RimeInputEngine.NEURAL_SPACE_UNSEEN_WAIT_MS
) : InputEngine {

    private data class LastCommitRecord(
        val rawCode: String, val canonicalPinyin: String, val committedText: String,
        val shownTop1: String, val precedingTail: String, val appDomainId: Int, val timestampMs: Long
    )

    private data class PendingSpatialTap(val keyChar: Char, val normX: Float, val normY: Float)

    private val lock = Any()
    private val _state = MutableStateFlow(EngineState())
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    @Volatile var inputScheme: InputScheme = initialScheme
    @Volatile var isBaseLexiconReady: Boolean = false
    @Volatile var settingsProvider: () -> AppSettings = { AppSettings() }
    @Volatile var allowPersonalization: () -> Boolean = { !isIncognito }
    @Volatile var precedingContextProvider: () -> String = { "" }
    @Volatile var afterContextProvider: () -> String = { "" }
    @Volatile var chatContextProvider: () -> String = { "" }
    @Volatile var targetPackageProvider: () -> String = { "" }
    @Volatile var passwordFieldProvider: () -> Boolean = { false }
    @Volatile var deviceHealthyForL2Provider: () -> Boolean = { true }
    @Volatile var onAsyncCandidatesUpdated: (() -> Unit)? = null
    @Volatile var openCcDirProvider: () -> String = { "" }
    @Volatile var traditionalModeProvider: () -> Int = { 0 }

    private val revisionGen = AtomicLong(0L)
    val flypy14InputRevision: Long get() = revisionGen.get()

    @Volatile private var isIncognito: Boolean = false
    @Volatile private var fixedCandidateOrder: Boolean = false
    @Volatile private var normalizedSnippets: List<SnippetEntry> = emptyList()
    @Volatile private var lastCommittedText: String = ""
    @Volatile private var pendingSpatialTap: PendingSpatialTap? = null
    @Volatile private var frozenForTouch: Boolean = false

    private val l1Coord = V2L1AsyncCoordinator(
        gateway, typingNeuralDispatcher, { revisionGen.get() }, { frozenForTouch }, ::onL1Result
    )

    private var rawCode: String = ""
    private val spatialKeys = ArrayList<V2SpatialKey>(48)
    private val tapCoords = ArrayList<PendingSpatialTap?>(48)
    private var committedPrefixText: String = ""
    private val committedSegments = ArrayList<Pair<String, String>>(8)
    private val lockedSyllables = ArrayList<String>(8)
    private var activeBrowseSyllable: String = ""
    private var currentCandidates: List<V2Candidate> = emptyList()
    private var visibleCandidates: List<FlypyCandidate> = emptyList()
    private var maxCandidatesLimit: Int = DEFAULT_MAX_CANDIDATES
    private var hasPagedBeyondFirst: Boolean = false
    private var slot0Pinned: Boolean = false
    private var lastCommitRecord: LastCommitRecord? = null
    private var ctxCacheValid: Boolean = false
    private var cachedBeforeCtx: String = ""
    private var cachedAfterCtx: String = ""
    private var cachedDomainId: Int = 0
    private var l2Job: Job? = null
    private var cloudJob: Job? = null

    fun isAvailable(): Boolean = gateway.isNativeLoaded() && isBaseLexiconReady
    fun recordNormalizedTap(keyId: Char, normX: Float, normY: Float) { pendingSpatialTap = PendingSpatialTap(keyId, normX, normY) }
    fun isSlot0Pinned(): Boolean = synchronized(lock) { slot0Pinned }
    fun hydrateUserMemoryToNative(): Int = EngineV2Helpers.hydrateUserMemory(gateway, userMemory, effectiveIncognito())
    fun pinnedWordsForCurrentCandidates(): Set<String> = synchronized(lock) {
        EngineV2Helpers.pinnedWordsIn(currentCandidates, userMemory, effectiveIncognito() || passwordFieldProvider())
    }
    override fun updateSnippets(snippets: List<SnippetEntry>, nowMillis: Long) { normalizedSnippets = CandidateMerger.normalizeSnippets(snippets) }
    override fun recordExternalCommit(text: String) { if (text.isNotBlank()) lastCommittedText = text }
    override fun setFixedCandidateOrder(fixedOrder: Boolean?) { fixedCandidateOrder = fixedOrder == true }

    fun onUiFrameRendered(renderedCode: String, candidates: List<FlypyCandidate>) = synchronized(lock) {
        if (rawCode.isNotEmpty() && rawCode == renderedCode && candidates.isNotEmpty() && l1Coord.pendingSilentFrameGen != revisionGen.get()) slot0Pinned = true
    }

    fun freezeCandidates() = synchronized(lock) {
        frozenForTouch = true; l1Coord.resetCadence(); cancelAsyncLocked(clearPrefixCache = false)
    }

    fun predictNextPhrases(precedingContext: String, maxResults: Int = 6): List<String> =
        if (!isAvailable() || precedingContext.isBlank() || maxResults <= 0) emptyList()
        else gateway.predictNextPhrases(precedingContext, maxResults, effectiveIncognito() || passwordFieldProvider())
            .mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }.distinct()

    fun refreshSessionContext(clearBefore: Boolean = false) {
        synchronized(lock) { invalidateContextCacheLocked() }
        val incognito = effectiveIncognito(); val pwd = passwordFieldProvider()
        val sink = SessionCacheSink { b, a, c, d -> gateway.updateSessionCache(b, a, c, d) }
        if (clearBefore || incognito || pwd) {
            sessionCacheExtractor.clear(sink = sink, clearSink = { gateway.clearSessionCache() })
            if (incognito || pwd) return
        }
        val pkg = targetPackageProvider()
        sessionCacheExtractor.extractAndPush(
            precedingContextProvider(), afterContextProvider(), chatContextProvider(), pkg, false, sink,
            passwordField = false, editorKey = pkg, clearSink = { gateway.clearSessionCache() }
        )
    }

    override fun setIncognitoMode(incognito: Boolean) {
        isIncognito = incognito
        synchronized(lock) { invalidateContextCacheLocked(); if (incognito) { cancelAsyncLocked(true); lastCommitRecord = null } }
        if (incognito) sessionCacheExtractor.clear(
            sink = SessionCacheSink { b, a, c, d -> gateway.updateSessionCache(b, a, c, d) },
            clearSink = { gateway.clearSessionCache() }
        )
    }

    override fun requestMoreCandidates(minCount: Int) = synchronized(lock) {
        if (rawCode.isEmpty()) return
        hasPagedBeyondFirst = true
        val nextLimit = maxOf(maxCandidatesLimit, minCount.coerceIn(DEFAULT_MAX_CANDIDATES, 120))
        if (nextLimit != maxCandidatesLimit) {
            maxCandidatesLimit = nextLimit
            recomputePass1Locked(allowAsync = false)
        }
    }

    fun browseSyllable(target: String?) = synchronized(lock) {
        if (rawCode.isEmpty()) return
        activeBrowseSyllable = target?.trim().orEmpty(); revisionGen.incrementAndGet()
        recomputePass1Locked(allowAsync = activeBrowseSyllable.isNotEmpty())
    }

    fun pickFlypy14Reading(target: String): EngineResult = synchronized(lock) {
        if (rawCode.isEmpty()) return@synchronized EngineResult.PassThrough
        activeBrowseSyllable = EngineV2Helpers.applyPickReading(rawCode, lockedSyllables, target)
        revisionGen.incrementAndGet(); recomputePass1Locked(allowAsync = true); EngineResult.Consumed
    }

    fun lockFlypy14Syllable(syllable: String): EngineResult = synchronized(lock) {
        val clean = syllable.trim()
        if (clean.isEmpty()) return@synchronized EngineResult.Consumed
        if (rawCode.isEmpty()) return@synchronized EngineResult.PassThrough
        lockedSyllables.addAll(clean.split(' ').filter(String::isNotEmpty))
        activeBrowseSyllable = ""; revisionGen.incrementAndGet(); recomputePass1Locked(allowAsync = true)
        EngineResult.Consumed
    }

    fun unlockFlypy14SyllableAt(index: Int): EngineResult = synchronized(lock) {
        if (index !in lockedSyllables.indices) return@synchronized EngineResult.Consumed
        while (lockedSyllables.size > index) lockedSyllables.removeAt(lockedSyllables.lastIndex)
        activeBrowseSyllable = ""; revisionGen.incrementAndGet(); recomputePass1Locked(allowAsync = true)
        EngineResult.Consumed
    }

    fun pinCandidate(word: String): Boolean = applyPinOrBlock(word, UnifiedUserMemory.PIN_STATE_PINNED)
    fun unpinCandidate(word: String): Boolean = applyPinOrBlock(word, UnifiedUserMemory.PIN_STATE_NORMAL)
    fun blockCandidate(word: String): Boolean = applyPinOrBlock(word, UnifiedUserMemory.PIN_STATE_BLOCKED)

    private fun applyPinOrBlock(word: String, state: Int): Boolean {
        val clean = word.trim()
        if (clean.isEmpty() || effectiveIncognito() || passwordFieldProvider()) return false
        return synchronized(lock) {
            val canonical = currentCandidates.firstOrNull { it.text == clean }?.reading?.takeIf(String::isNotBlank)
                ?: effectiveLockedPrefixPinyin()
            val entry = userMemory?.setPinOrBlock(canonical, clean, state, incognito = false)
            val resolvedKey = entry?.canonicalPinyin ?: canonical
            if (resolvedKey.isNotBlank()) {
                gateway.setPinOrBlock(resolvedKey, clean, state)
                if (entry != null && state != UnifiedUserMemory.PIN_STATE_BLOCKED) {
                    gateway.upsertUserEntry(entry.canonicalPinyin, entry.text, entry.logBoost, entry.flags)
                }
            }
            if (rawCode.isNotEmpty()) { revisionGen.incrementAndGet(); recomputePass1Locked(allowAsync = false) }
            entry != null || resolvedKey.isNotBlank()
        }
    }

    fun onUndoDeletedText(deletedText: String) {
        val clean = deletedText.trim()
        if (clean.isEmpty() || effectiveIncognito() || passwordFieldProvider()) return
        val record = synchronized(lock) { lastCommitRecord }
        val matchesRecent = record != null && (record.committedText == clean || record.committedText.endsWith(clean))
        val canonical = if (matchesRecent) record!!.canonicalPinyin else ""
        EngineV2Helpers.syncUndoDeletionToNative(gateway, userMemory, clean, canonical)
        if (matchesRecent && (clockMs() - record!!.timestampMs) <= UnifiedUserMemory.UNDO_WINDOW_MS) {
            replayCollector?.recordFailureEvent(
                axisHint = "undo_correction", rawCode = record.rawCode, expectedText = "[reverted:$clean]",
                shownTop1 = record.shownTop1, reason = LocalReplayCollector.REASON_UNDO_CORRECTION_5S,
                incognito = false, passwordField = false,
                precedingTail = record.precedingTail, appDomainId = record.appDomainId
            )
            synchronized(lock) { lastCommitRecord = null }
        }
    }

    override fun onKey(key: KeyInput): EngineResult = synchronized(lock) {
        when (key) {
            is KeyInput.CharKey -> handleCharKeyLocked(key.char, key.nowMillis)
            is KeyInput.Backspace -> handleBackspaceLocked()
            KeyInput.Space -> handleSpaceLocked()
            KeyInput.Enter -> handleEnterLocked()
            is KeyInput.CommaOrPeriod -> handleCommaOrPeriodLocked(key.isComma, key.commaPeriodQuickSelect)
        }
    }

    override fun select(index: Int): EngineResult = synchronized(lock) {
        if (rawCode.isEmpty() || index !in visibleCandidates.indices) EngineResult.PassThrough
        else commitSelectedCandidateLocked(index = index, isExplicitPick = true)
    }

    override fun clear() = synchronized(lock) {
        resetCompositionLocked(clearPrefixCache = true)
        _state.value = EngineState()
    }

    override fun flush(): String = synchronized(lock) {
        if (rawCode.isEmpty() && committedPrefixText.isEmpty()) return@synchronized ""
        val out = committedPrefixText + (visibleCandidates.firstOrNull()?.text ?: rawCode)
        resetCompositionLocked(clearPrefixCache = true)
        _state.value = EngineState()
        out
    }

    private fun handleCharKeyLocked(ch: Char, nowMillis: Long): EngineResult {
        val isSnippetTrigger = (ch == ';' || ch == '/') && rawCode.isEmpty()
        val isCodeChar = isAcceptedCodeChar(ch) ||
            ((rawCode.startsWith(";") || rawCode.startsWith("/")) && (ch in 'a'..'z' || ch in '0'..'9'))
        if (!isSnippetTrigger && !isCodeChar) {
            val mapped = gateway.mapPunctuation(ch, fullShape = true)
            if (rawCode.isEmpty() && committedPrefixText.isEmpty()) {
                return if (mapped != ch.toString()) EngineResult.Commit(mapped, remainComposing = false)
                else EngineResult.PassThrough
            }
            return EngineResult.Commit(flush() + mapped, remainComposing = false)
        }
        val tap = pendingSpatialTap?.takeIf { it.keyChar == ch }
        pendingSpatialTap = null
        val neighbors = if (inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14) {
            TouchSpatialCalibrator.FLYPY14_NEIGHBOR_LAYOUT
        } else {
            TouchSpatialCalibrator.QWERTY_NEIGHBOR_LAYOUT
        }
        val spatialKey = tap?.let {
            spatialCalibrator.buildSpatialKey(ch, it.normX, it.normY, neighbors, settingsProvider().v2SpatialCorrectionEnabled)
        } ?: V2SpatialKey(keyChar = ch)
        rawCode += ch; spatialKeys.add(spatialKey); tapCoords.add(tap)
        activeBrowseSyllable = ""; maxCandidatesLimit = DEFAULT_MAX_CANDIDATES
        hasPagedBeyondFirst = false; frozenForTouch = false; slot0Pinned = false
        if (!isSnippetTrigger) l1Coord.recordKeystroke()
        revisionGen.incrementAndGet()
        recomputePass1Locked(allowAsync = true, nowMillis = nowMillis, fromKeystroke = true)
        return EngineResult.Consumed
    }

    private fun handleBackspaceLocked(): EngineResult {
        if (rawCode.isEmpty() && committedPrefixText.isEmpty()) return EngineResult.PassThrough
        l1Coord.resetCadence()
        if (rawCode.isEmpty()) {
            committedPrefixText = committedPrefixText.dropLast(1)
            if (committedSegments.isNotEmpty()) committedSegments.removeAt(committedSegments.lastIndex)
            if (committedPrefixText.isEmpty()) { resetCompositionLocked(true); _state.value = EngineState() }
            else { revisionGen.incrementAndGet(); publishCurrentStateLocked() }
            return EngineResult.Consumed
        }
        rawCode = rawCode.dropLast(1)
        if (spatialKeys.isNotEmpty()) spatialKeys.removeAt(spatialKeys.lastIndex)
        if (tapCoords.isNotEmpty()) tapCoords.removeAt(tapCoords.lastIndex)
        while (lockedSyllables.size > rawCode.length / 2) lockedSyllables.removeAt(lockedSyllables.lastIndex)
        activeBrowseSyllable = ""; frozenForTouch = false; slot0Pinned = false; revisionGen.incrementAndGet()
        if (rawCode.isEmpty() && committedPrefixText.isEmpty()) { resetCompositionLocked(true); _state.value = EngineState() }
        else recomputePass1Locked(allowAsync = rawCode.isNotEmpty())
        return EngineResult.Consumed
    }

    private fun handleSpaceLocked(): EngineResult {
        if (rawCode.isEmpty() && committedPrefixText.isEmpty()) return EngineResult.PassThrough
        l1Coord.cancelSilentFrame()
        if (!slot0Pinned && spaceUnseenWaitMs > 0L) {
            l1Coord.promoteDeferred()
            l1Coord.awaitResult(spaceUnseenWaitMs)?.let {
                applyBeamMergeLocked(it, preserveSlot0 = slot0Pinned, nowMillis = clockMs())
            }
        }
        return if (visibleCandidates.isNotEmpty()) commitSelectedCandidateLocked(0, isExplicitPick = false)
        else EngineResult.Commit(flush(), remainComposing = false)
    }

    private fun handleEnterLocked(): EngineResult {
        if (rawCode.isEmpty() && committedPrefixText.isEmpty()) return EngineResult.PassThrough
        val literal = committedPrefixText + rawCode
        resetCompositionLocked(clearPrefixCache = true)
        _state.value = EngineState()
        return EngineResult.Commit(literal, remainComposing = false)
    }

    private fun handleCommaOrPeriodLocked(isComma: Boolean, quickSelect: Boolean): EngineResult {
        val punct = gateway.mapPunctuation(if (isComma) ',' else '.', fullShape = true)
        if (rawCode.isEmpty() && committedPrefixText.isEmpty()) return EngineResult.Commit(punct, false)
        if (quickSelect && visibleCandidates.isNotEmpty()) {
            val picked = commitSelectedCandidateLocked(0, isExplicitPick = false)
            return if (picked is EngineResult.Commit) EngineResult.Commit(picked.text + punct, picked.remainComposing)
            else EngineResult.Commit(punct, false)
        }
        return EngineResult.Commit(flush() + punct, false)
    }

    private fun commitSelectedCandidateLocked(index: Int, isExplicitPick: Boolean): EngineResult {
        val pickedUi = visibleCandidates[index]
        val pickedV2 = currentCandidates.firstOrNull { it.text == pickedUi.text }
        val shownTop1 = visibleCandidates.firstOrNull()?.text.orEmpty()
        val incognito = effectiveIncognito()
        val password = passwordFieldProvider()
        val snapshotCode = rawCode
        val hadLocks = lockedSyllables.isNotEmpty()
        val hadPaging = hasPagedBeyondFirst
        val consumed = (pickedV2?.consumedKeys ?: snapshotCode.length).coerceIn(1, snapshotCode.length.coerceAtLeast(1))
        val convertedText = maybeConvertTraditional(pickedUi.text)
        val reading = pickedV2?.reading.orEmpty()

        if (consumed < snapshotCode.length) {
            committedPrefixText += convertedText
            committedSegments.add(reading to convertedText)
            rawCode = snapshotCode.substring(consumed)
            repeat(consumed.coerceAtMost(spatialKeys.size)) { spatialKeys.removeAt(0) }
            repeat(consumed.coerceAtMost(tapCoords.size)) { tapCoords.removeAt(0) }
            EngineV2Helpers.advanceLockedAfterPartialCommit(lockedSyllables, activeBrowseSyllable, consumed)
            activeBrowseSyllable = ""; frozenForTouch = false; slot0Pinned = false
            invalidateContextCacheLocked(); l1Coord.resetCadence(); revisionGen.incrementAndGet()
            recomputePass1Locked(allowAsync = true)
            return EngineResult.Consumed
        }

        val fullCommitText = committedPrefixText + convertedText
        val fullReading = (committedSegments.map { it.first } + reading).filter(String::isNotBlank).joinToString(" ")
        val didSegmentCommit = committedSegments.isNotEmpty()
        val segmentsSnapshot = if (didSegmentCommit) committedSegments.toList() + (reading to convertedText) else emptyList()
        val tapsSnapshot = tapCoords.mapNotNull { it?.let { t -> Triple(t.keyChar, t.normX, t.normY) } }
        val beforeTail = (if (ctxCacheValid) cachedBeforeCtx else precedingContextProvider()).takeLast(16)
        val domainId = if (ctxCacheValid) cachedDomainId else sessionCacheExtractor.currentSnapshot.appDomainId

        if (!incognito && !password && allowPersonalization()) {
            val savedKey = EngineV2Helpers.recordCommitLearningAndReplay(
                gateway, userMemory, spatialCalibrator, replayCollector, inputScheme, snapshotCode,
                fullReading, fullCommitText, shownTop1, didSegmentCommit, segmentsSnapshot, tapsSnapshot,
                index, isExplicitPick, hadLocks, hadPaging, beforeTail, domainId
            )
            lastCommitRecord = LastCommitRecord(
                snapshotCode, savedKey, fullCommitText, shownTop1, beforeTail, domainId, clockMs()
            )
        }
        lastCommittedText = fullCommitText
        resetCompositionLocked(clearPrefixCache = true)
        _state.value = EngineState()
        return EngineResult.Commit(fullCommitText, remainComposing = false)
    }

    private fun resolveCompositionContextLocked(incognito: Boolean, password: Boolean): Triple<String, String, Int> {
        if (incognito || password) {
            if (ctxCacheValid) { invalidateContextCacheLocked(); gateway.clearSessionCache() }
            return Triple("", "", 0)
        }
        if (!ctxCacheValid) {
            val beforeCtx = precedingContextProvider().takeLast(300)
            val afterCtx = afterContextProvider().take(32)
            val chatCtx = chatContextProvider().takeLast(300)
            val pkg = targetPackageProvider()
            val snap = sessionCacheExtractor.extractAndPush(
                before = beforeCtx, after = afterCtx, chat = chatCtx, pkg = pkg, incognito = false,
                sink = SessionCacheSink { b, a, c, d -> gateway.updateSessionCache(b, a, c, d) },
                passwordField = false, editorKey = pkg, clearSink = { gateway.clearSessionCache() }
            )
            cachedBeforeCtx = beforeCtx; cachedAfterCtx = afterCtx; cachedDomainId = snap.appDomainId
            ctxCacheValid = true
        }
        return Triple(cachedBeforeCtx, cachedAfterCtx, cachedDomainId)
    }

    private fun recomputePass1Locked(allowAsync: Boolean, nowMillis: Long = clockMs(), fromKeystroke: Boolean = false) {
        cancelAsyncLocked(clearPrefixCache = false)
        val gen = revisionGen.get()
        if (rawCode.isEmpty()) {
            currentCandidates = emptyList(); visibleCandidates = emptyList(); publishCurrentStateLocked(); return
        }
        val incognito = effectiveIncognito()
        val password = passwordFieldProvider()
        val settings = settingsProvider()
        val (beforeCtx, afterCtx, domainId) = resolveCompositionContextLocked(incognito, password)
        val isSpecial = rawCode.startsWith(";") || rawCode.startsWith("/")
        val req = V2DecodeRequest(
            rawCode = rawCode, lockedPrefixPinyin = effectiveLockedPrefixPinyin(),
            precedingContext = beforeCtx, afterContext = afterCtx, appDomainId = domainId,
            maxCandidates = maxCandidatesLimit,
            fuzzyMask = if (settings.v2FuzzyPinyinEnabled) settings.v2FuzzyPinyinMask else 0,
            enableSpatial = settings.v2SpatialCorrectionEnabled, incognito = incognito || password,
            spatialKeys = spatialKeys.toList()
        )
        val pass1Raw = if (isSpecial) emptyList() else gateway.decodePass1(req)
        currentCandidates = EngineV2Helpers.filterAndApplyPinBlock(pass1Raw, userMemory, incognito || password)
        visibleCandidates = buildUiCandidates(rawCode, currentCandidates, nowMillis)

        val cleanLen = if (rawCode.indexOf('\'') < 0) rawCode.length else rawCode.count { it != '\'' }
        val isCompleteSyllable = cleanLen >= 2 && (cleanLen and 1) == 0
        val hasFullMixedPass1 = !isCompleteSyllable && cleanLen >= 5 && pass1Raw.any {
            (it.flags and (V2Candidate.FLAG_MIXED_EN or V2Candidate.FLAG_SENTENCE)) == (V2Candidate.FLAG_MIXED_EN or V2Candidate.FLAG_SENTENCE) && it.consumedKeys == cleanLen
        }
        val hasCtxOddLookahead = cleanLen == 3 && beforeCtx.isNotEmpty() && pass1Raw.firstOrNull()?.let { it.consumedKeys == 3 && it.text.any { ch -> ch in '\u4E00'..'\u9FFF' } } == true
        val shouldRunL1 = allowAsync && !isSpecial && !fixedCandidateOrder && (isCompleteSyllable || hasFullMixedPass1 || hasCtxOddLookahead) && gateway.isNeuralLoaded()
        if (shouldRunL1) {
            val coalesceMs = l1Coord.decideCoalesceMs(cleanLen / 2, fromKeystroke)
            l1Coord.dispatch(gen, req, nowMillis, coalesceMs)
            if (l1Coord.productionScheduler != null) {
                val silentArmed = coalesceMs == 0L && singleFrameFusionWindowMs > 0L &&
                    l1Coord.armSilentFrame(gen, singleFrameFusionWindowMs) { flushPendingSilentFrame(gen) }
                if (!silentArmed) publishCurrentStateLocked()
                else if (!_state.value.isComposing) publishCurrentStateLocked(emptyCandidates = true)
            } else {
                if (singleFrameFusionWindowMs > 0L) {
                    l1Coord.awaitResult(singleFrameFusionWindowMs)?.let { applyBeamMergeLocked(it, slot0Pinned, clockMs()) }
                }
                publishCurrentStateLocked()
            }
        } else {
            publishCurrentStateLocked()
        }

        if (allowAsync && !isSpecial && !fixedCandidateOrder && isCompleteSyllable) {
            maybeDispatchL2ArbiterLocked(gen, beforeCtx, incognito, password)
            maybeDispatchCloudFallbackLocked(gen, beforeCtx, incognito, password)
        }
    }

    private fun flushPendingSilentFrame(gen: Long) {
        val published = synchronized(lock) {
            if (gen != revisionGen.get() || rawCode.isEmpty() || l1Coord.consumeSilentFrame(gen) == null) return
            publishCurrentStateLocked()
            if (visibleCandidates.isNotEmpty()) slot0Pinned = true
            true
        }
        if (published) onAsyncCandidatesUpdated?.invoke()
    }

    private fun onL1Result(gen: Long, beam: List<V2Candidate>?, nowMillis: Long) {
        if (beam.isNullOrEmpty()) { flushPendingSilentFrame(gen); return }
        var updated = false
        var timerToCancel: Flypy14ScheduledTask? = null
        synchronized(lock) {
            if (gen != revisionGen.get() || frozenForTouch || rawCode.isEmpty() || !l1Coord.claimResultIfPending(gen)) return
            timerToCancel = l1Coord.consumeSilentFrame(gen)
            val wasSilent = timerToCancel != null
            updated = applyBeamMergeLocked(beam, !wasSilent && slot0Pinned, nowMillis)
            if (updated || wasSilent) { publishCurrentStateLocked(); updated = true }
        }
        timerToCancel?.cancel()
        if (updated) onAsyncCandidatesUpdated?.invoke()
    }

    private fun applyBeamMergeLocked(beam: List<V2Candidate>, preserveSlot0: Boolean, nowMillis: Long): Boolean {
        val filtered = EngineV2Helpers.filterAndApplyPinBlock(beam, userMemory, effectiveIncognito() || passwordFieldProvider())
        if (filtered.isEmpty()) return false
        currentCandidates = EngineV2Helpers.mergeBeamWithPass1(currentCandidates, filtered, preserveSlot0)
        visibleCandidates = buildUiCandidates(rawCode, currentCandidates, nowMillis)
        return true
    }

    private fun maybeDispatchL2ArbiterLocked(gen: Long, beforeCtx: String, incognito: Boolean, password: Boolean) {
        val arbiter = l2Arbiter ?: return; val cs = scope ?: return
        if (!settingsProvider().v2L2ArbiterEnabled || currentCandidates.size < 2) return
        if (!arbiter.shouldTrigger(
                syllableCount = (rawCode.length / 2).coerceAtLeast(1),
                top1Score = currentCandidates[0].score, top2Score = currentCandidates[1].score,
                touched = frozenForTouch, incognito = incognito,
                thermalOk = deviceHealthyForL2Provider(), passwordField = password
            )
        ) return
        val batchTexts = currentCandidates.take(L2ArbiterCoordinator.MAX_ARBITRATE_CANDIDATES).map { it.text }
        val reqId = arbiter.nextRequestId()
        l2Job = cs.launch {
            val scores = arbiter.arbitrate(
                prefixCtx = beforeCtx, candidates = batchTexts,
                timeoutMs = L2ArbiterCoordinator.DEFAULT_ARBITRATE_TIMEOUT_MS,
                requestId = reqId, incognito = incognito, passwordField = password
            )
            if (scores.size < 2) return@launch
            val changed = synchronized(lock) {
                if (gen != revisionGen.get() || frozenForTouch || currentCandidates.size < 2) return@synchronized false
                val res = arbiter.mergeArbiterScores(currentCandidates, scores, slot0Pinned, frozenForTouch, !slot0Pinned)
                if (res.promotedToSlot0 || res.insertedAtSlot1) {
                    currentCandidates = res.candidates; visibleCandidates = buildUiCandidates(rawCode, currentCandidates, clockMs())
                    publishCurrentStateLocked(); true
                } else false
            }
            if (changed) onAsyncCandidatesUpdated?.invoke()
        }
    }

    private fun maybeDispatchCloudFallbackLocked(gen: Long, beforeCtx: String, incognito: Boolean, password: Boolean) {
        if (incognito || password || !settingsProvider().v2CloudCandidatesEnabled) return
        val provider = cloudProviderProvider().takeIf { it !== NoOpCloudCandidateProvider } ?: return
        val cs = scope ?: return
        val sanitizedPinyin = currentCandidates.firstOrNull()?.reading?.ifBlank { rawCode } ?: rawCode
        cloudJob = cs.launch {
            val cloudTexts = runCatching {
                provider.fetchCandidates(sanitizedPinyin, beforeCtx.takeLast(4), CloudCandidateProvider.DEFAULT_TIMEOUT_MS, incognito)
            }.getOrDefault(emptyList())
            if (cloudTexts.isEmpty()) return@launch
            val changed = synchronized(lock) {
                if (gen != revisionGen.get() || frozenForTouch || currentCandidates.isEmpty()) return@synchronized false
                val next = EngineV2Helpers.mergeCloudSuggestions(currentCandidates, cloudTexts, sanitizedPinyin, rawCode.length)
                    ?: return@synchronized false
                currentCandidates = next; visibleCandidates = buildUiCandidates(rawCode, currentCandidates, clockMs())
                publishCurrentStateLocked(); true
            }
            if (changed) onAsyncCandidatesUpdated?.invoke()
        }
    }

    private fun buildUiCandidates(code: String, v2List: List<V2Candidate>, nowMillis: Long): List<FlypyCandidate> {
        val base = v2List.map { c -> val t = maybeConvertTraditional(c.text); FlypyCandidate(text = t, displayText = t) }
        return CandidateMerger.mergeCandidates(code, base, normalizedSnippets, lastCommittedText, nowMillis, true)
    }

    private fun publishCurrentStateLocked(emptyCandidates: Boolean = false) {
        _state.value = EngineV2Helpers.buildEngineState(
            inputScheme, rawCode, committedPrefixText, lockedSyllables.toList(),
            activeBrowseSyllable, currentCandidates,
            if (emptyCandidates) emptyList() else visibleCandidates, maxCandidatesLimit
        )
    }

    private fun invalidateContextCacheLocked() {
        ctxCacheValid = false; cachedBeforeCtx = ""; cachedAfterCtx = ""; cachedDomainId = 0
    }

    private fun resetCompositionLocked(clearPrefixCache: Boolean) {
        cancelAsyncLocked(clearPrefixCache)
        invalidateContextCacheLocked(); l1Coord.resetCadence()
        rawCode = ""; spatialKeys.clear(); tapCoords.clear(); committedPrefixText = ""
        committedSegments.clear(); lockedSyllables.clear(); activeBrowseSyllable = ""
        currentCandidates = emptyList(); visibleCandidates = emptyList()
        maxCandidatesLimit = DEFAULT_MAX_CANDIDATES; hasPagedBeyondFirst = false
        frozenForTouch = false; slot0Pinned = false; revisionGen.incrementAndGet()
    }

    private fun cancelAsyncLocked(clearPrefixCache: Boolean) {
        l1Coord.cancelAll()
        l2Job?.cancel(); l2Job = null; l2Arbiter?.cancelActive()
        cloudJob?.cancel(); cloudJob = null
        gateway.cancelPending(clearPrefixCache = clearPrefixCache)
    }

    private fun effectiveLockedPrefixPinyin(): String =
        (lockedSyllables + listOfNotNull(activeBrowseSyllable.takeIf(String::isNotEmpty))).joinToString(" ")

    private fun maybeConvertTraditional(text: String): String {
        val mode = traditionalModeProvider()
        return if (mode <= 0 || text.isEmpty()) text else gateway.convertTraditional(text, openCcDirProvider(), mode)
    }

    private fun effectiveIncognito(): Boolean = isIncognito || settingsProvider().manualIncognitoMode

    private fun isAcceptedCodeChar(ch: Char): Boolean =
        ch in 'a'..'z' || (inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 && ch in Flypy14KeyHelper.AMBIGUOUS_TOKENS) || ch == '\''

    companion object {
        const val DEFAULT_MAX_CANDIDATES: Int = 40
    }
}

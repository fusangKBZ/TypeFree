package com.typefree.ime.ime.engine.v2

import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.EngineCoreMode
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.SnippetEntry
import com.typefree.ime.ime.engine.EngineResult
import com.typefree.ime.ime.engine.EngineState
import com.typefree.ime.ime.engine.Flypy14AdaptiveInference
import com.typefree.ime.ime.engine.Flypy14AdaptiveScheduler
import com.typefree.ime.ime.engine.Flypy14KeyHelper
import com.typefree.ime.ime.engine.Flypy14ScheduledTask
import com.typefree.ime.ime.engine.Flypy14SlotCharIndex
import com.typefree.ime.ime.engine.InputEngine
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.engine.ProductionNeuralAsyncDispatcher
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.flypy.FlypyCandidate
import com.typefree.ime.ime.v2.LocalReplayCollector
import com.typefree.ime.ime.v2.TouchSpatialCalibrator
import com.typefree.ime.ime.v2.UnifiedUserMemory
import com.typefree.imecore.TypeNeoV2Bridge
import com.typefree.imecore.V2Candidate
import com.typefree.imecore.V2DecodeRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Abstraction over [TypeNeoV2Bridge] so [Flypy14NativeEngineV2] runs directly on `libtypeneo_v2.so`
 * on device while supporting deterministic fake injection in pure JVM unit tests.
 */
interface V2NativeGateway {
    fun isNativeLoaded(): Boolean
    fun isNeuralLoaded(): Boolean
    fun decodePass1(req: V2DecodeRequest): List<V2Candidate>
    fun decodeNeuralBeam(req: V2DecodeRequest): List<V2Candidate>
    fun predictNextPhrases(precedingContext: String, maxResults: Int = 6, incognito: Boolean = false): List<V2Candidate>
    fun cancelPending(clearPrefixCache: Boolean = false)
    fun upsertUserEntry(canonicalPinyin: String, text: String, logBoost: Float, flags: Int): Boolean
    fun deleteUserEntry(canonicalPinyin: String, text: String): Boolean
    fun setPinOrBlock(canonicalPinyin: String, text: String, state: Int): Boolean
    fun clearUserLayer()
    fun updateSessionCache(beforeCtx: String, afterCtx: String, chatCtx: String, appDomainId: Int)
    fun clearSessionCache()
    fun recordUndoRejection(text: String) {}
    fun mapPunctuation(asciiKey: Char, fullShape: Boolean): String
    fun convertTraditional(text: String, openCcDir: String, mode: Int): String
}

object TypeNeoV2BridgeGateway : V2NativeGateway {
    override fun isNativeLoaded(): Boolean = TypeNeoV2Bridge.isNativeLoaded()
    override fun isNeuralLoaded(): Boolean = TypeNeoV2Bridge.isNeuralLoaded()
    override fun decodePass1(req: V2DecodeRequest): List<V2Candidate> = TypeNeoV2Bridge.decodePass1(req)
    override fun decodeNeuralBeam(req: V2DecodeRequest): List<V2Candidate> = TypeNeoV2Bridge.decodeNeuralBeam(req)
    override fun predictNextPhrases(precedingContext: String, maxResults: Int, incognito: Boolean): List<V2Candidate> =
        TypeNeoV2Bridge.predictNextPhrases(precedingContext, maxResults, incognito)
    override fun cancelPending(clearPrefixCache: Boolean) = TypeNeoV2Bridge.cancelPending(clearPrefixCache)
    override fun upsertUserEntry(canonicalPinyin: String, text: String, logBoost: Float, flags: Int): Boolean =
        TypeNeoV2Bridge.upsertUserEntry(canonicalPinyin, text, logBoost, flags)
    override fun deleteUserEntry(canonicalPinyin: String, text: String): Boolean =
        TypeNeoV2Bridge.deleteUserEntry(canonicalPinyin, text)
    override fun setPinOrBlock(canonicalPinyin: String, text: String, state: Int): Boolean =
        TypeNeoV2Bridge.setPinOrBlock(canonicalPinyin, text, state)
    override fun clearUserLayer() = TypeNeoV2Bridge.clearUserLayer()
    override fun updateSessionCache(beforeCtx: String, afterCtx: String, chatCtx: String, appDomainId: Int) =
        TypeNeoV2Bridge.updateSessionCache(beforeCtx, afterCtx, chatCtx, appDomainId)
    override fun clearSessionCache() = TypeNeoV2Bridge.clearSessionCache()
    override fun recordUndoRejection(text: String) = TypeNeoV2Bridge.recordUndoRejection(text)
    override fun mapPunctuation(asciiKey: Char, fullShape: Boolean): String =
        TypeNeoV2Bridge.mapPunctuation(asciiKey, fullShape)
    override fun convertTraditional(text: String, openCcDir: String, mode: Int): String =
        TypeNeoV2Bridge.convertTraditional(text, openCcDir, mode)
}

internal object EngineV2Helpers {
    fun filterAndApplyPinBlock(
        raw: List<V2Candidate>,
        userMemory: UnifiedUserMemory?,
        incognito: Boolean
    ): List<V2Candidate> {
        if (incognito || userMemory == null || raw.isEmpty()) return raw
        val kept = ArrayList<V2Candidate>(raw.size)
        val pinned = ArrayList<V2Candidate>(2)
        for (c in raw) {
            if (userMemory.isBlocked(c.reading, c.text, incognito = false)) continue
            val isPinned = c.reading.isNotBlank() && userMemory.lookup(c.reading, incognito = false)
                .any { it.text == c.text && it.pinState == UnifiedUserMemory.PIN_STATE_PINNED }
            if (isPinned) pinned.add(c) else kept.add(c)
        }
        return if (pinned.isEmpty()) kept else pinned + kept
    }

    fun mergeBeamWithPass1(
        current: List<V2Candidate>,
        filteredBeam: List<V2Candidate>,
        preserveSlot0: Boolean
    ): List<V2Candidate> {
        val seen = HashSet<String>()
        val merged = ArrayList<V2Candidate>(filteredBeam.size + current.size)
        if (preserveSlot0 && current.isNotEmpty()) {
            val head = current.first()
            seen.add(head.text)
            merged.add(head)
        }
        for (c in filteredBeam) if (seen.add(c.text)) merged.add(c)
        for (c in current) if (seen.add(c.text)) merged.add(c)
        return merged
    }

    fun buildFlypy14SyllableOptions(
        rawCode: String,
        lockedSyllables: List<String>,
        currentCandidates: List<V2Candidate>
    ): List<String> {
        val tail = rawCode.substring((lockedSyllables.size * 2).coerceAtMost(rawCode.length))
        if (tail.isEmpty()) return emptyList()
        val lockedCount = lockedSyllables.size
        val tailComments = ArrayList<String>(16)
        var preferredSyl: String? = null
        for (c in currentCandidates) {
            if (c.reading.isBlank() || (c.flags and V2Candidate.FLAG_MIXED_EN) != 0) continue
            val parts = c.reading.trim().lowercase().split(' ').filter { it.isNotEmpty() }
            if (parts.size <= lockedCount) continue
            val slice = parts.subList(lockedCount, parts.size)
            if (preferredSyl == null) preferredSyl = slice.firstOrNull()
            tailComments.add(slice.joinToString(" "))
            if (tailComments.size >= 16) break
        }
        val slots = Flypy14KeyHelper.findTrailingSlotsFromFirstAmbiguous(tail, maxSlots = 3)
        val slotIndex = Flypy14SlotCharIndex.shared
        val attestedPairWeights = if (slotIndex.isLoaded &&
            slots.size >= 2 &&
            slots[0].rawTokens.length == 2 &&
            slots[1].rawTokens.length == 2
        ) {
            slotIndex.topPinyinPairsWithWeightForSlotPair(
                slots[0].rawTokens[0], slots[0].rawTokens[1],
                slots[1].rawTokens[0], slots[1].rawTokens[1]
            )
        } else {
            emptyList()
        }
        val singleSylWeights = if (slotIndex.isLoaded && slots.isNotEmpty() && slots[0].rawTokens.length == 2) {
            slotIndex.topSingleSyllableWeightsForSlot(slots[0].rawTokens[0], slots[0].rawTokens[1])
        } else {
            emptyMap()
        }
        return Flypy14KeyHelper.matchSyllableCombinations(
            tailCode = tail,
            candidateComments = tailComments,
            attestedTwoSyllablePairs = attestedPairWeights.map { it.first },
            preferredSyllable = preferredSyl,
            attestedPairWeights = attestedPairWeights,
            singleSyllableWeights = singleSylWeights
        )
    }

    /**
     * Picks a 14-key reading for V2 matching P6.5 ergonomics: locks non-final readings immediately
     * so remaining syllables advance, while keeping final-segment readings in reversible highlight.
     */
    fun applyPickReading(
        rawCode: String,
        lockedSyllables: MutableList<String>,
        target: String
    ): String {
        val clean = target.trim().lowercase().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return ""
        val parts = clean.split(' ').filter(String::isNotEmpty)
        if (parts.isEmpty()) return ""
        val cleanKeyCount = rawCode.count { it != '\'' }
        val consumedAfterPick = (lockedSyllables.size + parts.size) * 2
        return if (consumedAfterPick < cleanKeyCount) {
            lockedSyllables.addAll(parts)
            ""
        } else {
            clean
        }
    }

    /**
     * Updates [lockedSyllables] after a partial candidate commit consuming [consumedKeys] tokens,
     * preserving any remaining syllables from a browsed multi-syllable reading.
     */
    fun advanceLockedAfterPartialCommit(
        lockedSyllables: MutableList<String>,
        activeBrowseSyllable: String,
        consumedKeys: Int
    ) {
        val browseParts = activeBrowseSyllable.trim().split(' ').filter(String::isNotEmpty)
        val combined = ArrayList<String>(lockedSyllables.size + browseParts.size)
        combined.addAll(lockedSyllables)
        combined.addAll(browseParts)
        val dropSyls = (consumedKeys / 2).coerceAtLeast(1).coerceAtMost(combined.size)
        lockedSyllables.clear()
        if (dropSyls < combined.size) {
            lockedSyllables.addAll(combined.subList(dropSyls, combined.size))
        }
    }

    fun buildEngineState(
        scheme: InputScheme,
        rawCode: String,
        committedPrefixText: String,
        lockedSyllables: List<String>,
        activeBrowseSyllable: String,
        currentCandidates: List<V2Candidate>,
        visibleCandidates: List<FlypyCandidate>,
        maxCandidatesLimit: Int
    ): EngineState {
        val sylOpts = if (scheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 &&
            rawCode.isNotEmpty() && !rawCode.startsWith(";") && !rawCode.startsWith("/")
        ) {
            buildFlypy14SyllableOptions(rawCode, lockedSyllables, currentCandidates)
        } else {
            emptyList()
        }
        val leadReading = currentCandidates.firstOrNull()?.reading.orEmpty()
        val preedit = committedPrefixText + when {
            leadReading.isNotEmpty() -> leadReading
            lockedSyllables.isNotEmpty() -> {
                val tail = rawCode.substring((lockedSyllables.size * 2).coerceAtMost(rawCode.length))
                lockedSyllables.joinToString("'") + if (tail.isNotEmpty()) "'$tail" else ""
            }
            else -> rawCode
        }
        return EngineState(
            preedit = preedit,
            rawCode = rawCode,
            candidates = visibleCandidates,
            hasMore = currentCandidates.size >= maxCandidatesLimit,
            isComposing = rawCode.isNotEmpty() || committedPrefixText.isNotEmpty(),
            t9Syllables = sylOpts,
            lockedSyllables = lockedSyllables,
            activeSyllable = activeBrowseSyllable
        )
    }

    fun hydrateUserMemory(gateway: V2NativeGateway, userMemory: UnifiedUserMemory?, incognito: Boolean): Int {
        if (userMemory == null || !gateway.isNativeLoaded() || incognito) return 0
        val entries = userMemory.exportEntriesForNative(incognito = false)
        gateway.clearUserLayer()
        for (e in entries) {
            if (e.pinState != UnifiedUserMemory.PIN_STATE_NORMAL) {
                gateway.setPinOrBlock(e.canonicalPinyin, e.text, e.pinState)
            }
            if (e.pinState != UnifiedUserMemory.PIN_STATE_BLOCKED) {
                gateway.upsertUserEntry(e.canonicalPinyin, e.text, e.logBoost, e.flags)
            }
        }
        return entries.size
    }

    fun pinnedWordsIn(candidates: List<V2Candidate>, userMemory: UnifiedUserMemory?, incognito: Boolean): Set<String> {
        if (userMemory == null || incognito || candidates.isEmpty()) return emptySet()
        val out = LinkedHashSet<String>()
        for (c in candidates) {
            if (c.reading.isNotBlank() && userMemory.lookup(c.reading, incognito = false)
                    .any { it.text == c.text && it.pinState == UnifiedUserMemory.PIN_STATE_PINNED }
            ) {
                out.add(c.text)
            }
        }
        return out
    }

    fun mergeCloudSuggestions(
        current: List<V2Candidate>,
        cloudTexts: List<String>,
        reading: String,
        rawCodeLength: Int
    ): List<V2Candidate>? {
        if (current.isEmpty() || cloudTexts.isEmpty()) return null
        val seen = current.mapTo(HashSet()) { it.text }
        val head = current.first()
        val inserted = cloudTexts.filter { it.isNotBlank() && seen.add(it) }.map { text ->
            V2Candidate(text, reading, head.score - 0.1f, 0f, 0f, V2Candidate.FLAG_SENTENCE, rawCodeLength)
        }
        if (inserted.isEmpty()) return null
        return listOf(head) + inserted + current.drop(1)
    }

    fun recordCommitLearningAndReplay(
        gateway: V2NativeGateway,
        userMemory: UnifiedUserMemory?,
        spatialCalibrator: TouchSpatialCalibrator,
        replayCollector: LocalReplayCollector?,
        scheme: InputScheme,
        snapshotCode: String,
        fullReading: String,
        fullCommitText: String,
        shownTop1: String,
        didSegmentCommit: Boolean,
        segments: List<Pair<String, String>>,
        taps: List<Triple<Char, Float, Float>>,
        index: Int,
        isExplicitPick: Boolean,
        hadLocks: Boolean,
        hadPaging: Boolean,
        beforeTail: String,
        domainId: Int
    ): String {
        val saved = if (didSegmentCommit) {
            userMemory?.recordSegmentedCommit(segments, incognito = false, passwordField = false)
        } else {
            userMemory?.recordCommit(fullReading, fullCommitText, isExplicitPick, incognito = false, passwordField = false)
        }
        if (saved != null) gateway.upsertUserEntry(saved.canonicalPinyin, saved.text, saved.logBoost, saved.flags)
        if (index == 0) {
            taps.forEach { (ch, nx, ny) -> spatialCalibrator.recordTapSuccess(ch, nx, ny, incognito = false) }
        }
        if (index > 0 || hadLocks || hadPaging) {
            val reason = when {
                hadLocks -> LocalReplayCollector.REASON_READING_CUT
                hadPaging || index >= 5 -> LocalReplayCollector.REASON_PAGE_FLIP
                else -> LocalReplayCollector.REASON_NON_TOP1_PICK
            }
            replayCollector?.recordFailureEvent(
                axisHint = if (scheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14) "flypy14" else "flypy26",
                rawCode = snapshotCode,
                expectedText = fullCommitText,
                shownTop1 = shownTop1,
                reason = reason,
                incognito = false,
                passwordField = false,
                precedingTail = beforeTail,
                appDomainId = domainId
            )
        }
        return saved?.canonicalPinyin ?: fullReading
    }

    fun syncUndoDeletionToNative(
        gateway: V2NativeGateway,
        userMemory: UnifiedUserMemory?,
        cleanDeleted: String,
        canonical: String
    ) {
        if (cleanDeleted.isNotBlank()) {
            gateway.recordUndoRejection(cleanDeleted)
        }
        if (userMemory?.recordUndoDeletion(cleanDeleted, canonical, incognito = false) == true && canonical.isNotBlank()) {
            val remaining = userMemory.lookup(canonical, incognito = false).firstOrNull { it.text == cleanDeleted }
            if (remaining != null) {
                gateway.upsertUserEntry(remaining.canonicalPinyin, remaining.text, remaining.logBoost, remaining.flags)
            } else {
                gateway.deleteUserEntry(canonical, cleanDeleted)
            }
        }
    }
}

/**
 * Latest-only, zero-queue-buildup L1 neural scheduler with adaptive rapid-burst coalescing and
 * non-blocking single-frame silent fusion for [Flypy14NativeEngineV2].
 */
internal class V2L1AsyncCoordinator(
    private val gateway: V2NativeGateway,
    private val dispatcher: ((Runnable) -> Unit)?,
    private val currentGen: () -> Long,
    private val isFrozen: () -> Boolean,
    private val onResult: (gen: Long, beam: List<V2Candidate>?, nowMillis: Long) -> Unit
) {
    private data class PendingTask(
        val gen: Long,
        val req: V2DecodeRequest,
        val nowMillis: Long,
        val latch: CountDownLatch,
        val resultRef: AtomicReference<List<V2Candidate>?>
    )

    private val adaptive = Flypy14AdaptiveInference()
    private val latestSlot = AtomicReference<PendingTask?>(null)
    private val drainScheduled = AtomicBoolean(false)

    @Volatile private var activeTask: PendingTask? = null
    private var coalesceHandle: Flypy14ScheduledTask? = null
    private var silentFrameHandle: Flypy14ScheduledTask? = null
    @Volatile var pendingSilentFrameGen: Long = -1L
        private set

    val productionScheduler: Flypy14AdaptiveScheduler?
        get() = (dispatcher as? ProductionNeuralAsyncDispatcher)?.adaptiveScheduler

    fun recordKeystroke() { adaptive.recordKeystroke() }
    fun resetCadence() { adaptive.resetKeystrokeCadence() }

    fun decideCoalesceMs(syllableCount: Int, fromKeystroke: Boolean): Long =
        if (productionScheduler != null) adaptive.decide(syllableCount, fromKeystroke).coalesceDelayMs else 0L

    fun dispatch(gen: Long, req: V2DecodeRequest, nowMillis: Long, coalesceMs: Long) {
        val task = PendingTask(gen, req, nowMillis, CountDownLatch(1), AtomicReference(null))
        activeTask = task
        val sched = productionScheduler
        if (coalesceMs > 0L && sched != null) {
            coalesceHandle = runCatching {
                sched.schedule(coalesceMs) {
                    if (gen != currentGen() || isFrozen()) task.latch.countDown() else enqueueLatest(task)
                }
            }.getOrElse { enqueueLatest(task); null }
        } else {
            enqueueLatest(task)
        }
    }

    fun armSilentFrame(gen: Long, windowMs: Long, onTimeout: () -> Unit): Boolean {
        val sched = productionScheduler ?: return false
        pendingSilentFrameGen = gen
        val handle = runCatching { sched.schedule(windowMs) { onTimeout() } }.getOrNull()
        if (handle == null) {
            pendingSilentFrameGen = -1L
            return false
        }
        silentFrameHandle = handle
        return true
    }

    fun consumeSilentFrame(gen: Long): Flypy14ScheduledTask? {
        if (pendingSilentFrameGen != gen) return null
        pendingSilentFrameGen = -1L
        val h = silentFrameHandle
        silentFrameHandle = null
        return h
    }

    fun cancelSilentFrame() {
        silentFrameHandle?.cancel()
        silentFrameHandle = null
        pendingSilentFrameGen = -1L
    }

    fun promoteDeferred() {
        val h = coalesceHandle ?: return
        coalesceHandle = null
        h.cancel()
        activeTask?.takeIf { it.gen == currentGen() }?.let { enqueueLatest(it) }
    }

    fun awaitResult(timeoutMs: Long): List<V2Candidate>? {
        val task = activeTask ?: return null
        if (!runCatching { task.latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)) return null
        if (task.gen != currentGen()) return null
        return task.resultRef.getAndSet(null)?.takeIf { it.isNotEmpty() }
    }

    fun claimResultIfPending(gen: Long): Boolean {
        val task = activeTask
        return !(task != null && task.gen == gen && task.resultRef.getAndSet(null) == null)
    }

    fun cancelAll() {
        cancelSilentFrame()
        coalesceHandle?.cancel()
        coalesceHandle = null
        latestSlot.getAndSet(null)?.latch?.countDown()
        activeTask?.latch?.countDown()
        activeTask = null
    }

    private fun enqueueLatest(task: PendingTask) {
        latestSlot.getAndSet(task)?.latch?.countDown()
        scheduleDrain()
    }

    private fun scheduleDrain() {
        val exec = dispatcher
        if (exec == null) {
            drainLoop()
            return
        }
        if (!drainScheduled.compareAndSet(false, true)) return
        val ok = runCatching {
            exec.invoke(Runnable {
                try {
                    drainLoop()
                } finally {
                    drainScheduled.set(false)
                    if (latestSlot.get() != null) scheduleDrain()
                }
            })
        }.isSuccess
        if (!ok) {
            drainScheduled.set(false)
            latestSlot.getAndSet(null)?.latch?.countDown()
        }
    }

    private fun drainLoop() {
        while (true) {
            val task = latestSlot.getAndSet(null) ?: return
            if (task.gen != currentGen() || isFrozen()) {
                task.latch.countDown()
                continue
            }
            val t0 = adaptive.clock.nowMs()
            val beam = runCatching { gateway.decodeNeuralBeam(task.req) }.getOrNull()
            if (task.req.rawCode.length >= 6 && beam != null) {
                adaptive.recordInferenceLatency(adaptive.clock.nowMs() - t0)
            }
            task.resultRef.set(beam)
            task.latch.countDown()
            onResult(task.gen, beam, task.nowMillis)
        }
    }
}

/**
 * Runtime A/B Engine Router (ADR-002 / Milestone 1):
 * Routes 14-key and 26-key Xiaohe typing between the Classic P6.5 [RimeInputEngine] and the
 * standalone zero-Rime [Flypy14NativeEngineV2] based on [AppSettings.engineCoreMode] without
 * breaking T9, Full Pinyin, custom Rime schemas, or any legacy [InputEngine] caller.
 */
class EngineRouter(
    val classicEngine: RimeInputEngine,
    val v2Engine: Flypy14NativeEngineV2,
    private val settingsProvider: () -> AppSettings = { AppSettings() }
) : InputEngine {

    private val _state = MutableStateFlow(EngineState())
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    @Volatile
    var onAsyncCandidatesUpdated: (() -> Unit)? = null

    @Volatile
    private var lastRoutedV2: Boolean = false

    init {
        val originalClassicAsync = classicEngine.onAsyncCandidatesUpdated
        classicEngine.onAsyncCandidatesUpdated = {
            originalClassicAsync?.invoke()
            if (!isV2Active()) {
                syncStateFromActive()
                onAsyncCandidatesUpdated?.invoke()
            }
        }
        v2Engine.onAsyncCandidatesUpdated = {
            if (isV2Active()) {
                syncStateFromActive()
                onAsyncCandidatesUpdated?.invoke()
            }
        }
        lastRoutedV2 = isV2Active()
        syncStateFromActive()
    }

    fun isV2Active(): Boolean {
        val settings = settingsProvider()
        if (settings.engineCoreMode != EngineCoreMode.NATIVE_V2) return false
        val scheme = settings.inputScheme
        val schemeSupported = scheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 ||
            scheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY
        return schemeSupported && v2Engine.isAvailable()
    }

    fun activeDelegate(): InputEngine {
        val useV2 = isV2Active()
        if (useV2 != lastRoutedV2) {
            if (lastRoutedV2) v2Engine.clear() else classicEngine.clear()
            lastRoutedV2 = useV2
        }
        return if (useV2) v2Engine else classicEngine
    }

    fun syncModeAndScheme(scheme: InputScheme) {
        classicEngine.setInputScheme(scheme)
        if (scheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 || scheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY) {
            v2Engine.inputScheme = scheme
        }
        activeDelegate()
        syncStateFromActive()
    }

    fun refreshActiveMode() {
        activeDelegate()
        syncStateFromActive()
    }

    fun currentInputRevision(): Long =
        if (isV2Active()) v2Engine.flypy14InputRevision else classicEngine.flypy14InputRevision

    fun freezeCandidates() {
        classicEngine.freezeCandidates()
        v2Engine.freezeCandidates()
    }

    fun onUiFrameRendered(rawCode: String, candidates: List<FlypyCandidate>) {
        if (isV2Active()) v2Engine.onUiFrameRendered(rawCode, candidates)
        else classicEngine.onUiFrameRendered(rawCode, candidates)
    }

    fun syncStateFromActive() {
        val delegate = if (isV2Active()) v2Engine else classicEngine
        _state.value = delegate.state.value
    }

    override fun onKey(key: KeyInput): EngineResult {
        val delegate = activeDelegate()
        val result = delegate.onKey(key)
        _state.value = delegate.state.value
        return result
    }

    override fun select(index: Int): EngineResult {
        val delegate = activeDelegate()
        val result = delegate.select(index)
        _state.value = delegate.state.value
        return result
    }

    override fun clear() {
        classicEngine.clear()
        v2Engine.clear()
        syncStateFromActive()
    }

    override fun flush(): String {
        val delegate = activeDelegate()
        val flushed = delegate.flush()
        _state.value = delegate.state.value
        return flushed
    }

    override fun updateSnippets(snippets: List<SnippetEntry>, nowMillis: Long) {
        classicEngine.updateSnippets(snippets, nowMillis)
        v2Engine.updateSnippets(snippets, nowMillis)
        syncStateFromActive()
    }

    override fun recordExternalCommit(text: String) {
        classicEngine.recordExternalCommit(text)
        v2Engine.recordExternalCommit(text)
    }

    override fun requestMoreCandidates(minCount: Int) {
        val delegate = activeDelegate()
        delegate.requestMoreCandidates(minCount)
        _state.value = delegate.state.value
    }

    override fun setIncognitoMode(incognito: Boolean) {
        classicEngine.setIncognitoMode(incognito)
        v2Engine.setIncognitoMode(incognito)
    }

    override fun setFixedCandidateOrder(fixedOrder: Boolean?) {
        classicEngine.setFixedCandidateOrder(fixedOrder)
        v2Engine.setFixedCandidateOrder(fixedOrder)
    }
}

package com.typefree.ime.ime

import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import kotlin.math.abs
import com.typefree.core.ime.enhancer.CodetableCodeDeriver
import com.typefree.core.ime.enhancer.PhraseSuggestion
import com.typefree.core.ime.enhancer.SafeMathEvaluator
import com.typefree.core.ime.enhancer.Utf8Safety
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.DefaultPresets
import com.typefree.ime.data.HistoryRetention
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.SnippetEntry
import com.typefree.ime.data.SnippetMatcher
import com.typefree.ime.data.stats.SchemeStatsKeys
import com.typefree.ime.data.stats.TokenFeatureKeys
import com.typefree.ime.i18n.AppStrings
import com.typefree.ime.ime.engine.CandidateContextReranker
import com.typefree.ime.ime.engine.ContextMatchScorer
import com.typefree.ime.ime.engine.EngineResult
import com.typefree.ime.ime.engine.InputEngine
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.engine.v2.EngineRouter
import com.typefree.ime.ime.engine.v2.Flypy14NativeEngineV2
import com.typefree.ime.ime.v2.CloudCandidateProvider
import com.typefree.ime.ime.v2.HttpCloudCandidateProvider
import com.typefree.ime.ime.v2.InMemoryUserMemoryStore
import com.typefree.ime.ime.v2.L2ArbiterCoordinator
import com.typefree.ime.ime.v2.LocalReplayCollector
import com.typefree.ime.ime.v2.NoOpCloudCandidateProvider
import com.typefree.ime.ime.v2.SessionCacheContextExtractor
import com.typefree.ime.ime.v2.SymSpellEnglishEngine
import com.typefree.ime.ime.v2.TouchSpatialCalibrator
import com.typefree.ime.ime.v2.UnifiedUserMemory
import com.typefree.ime.ime.predict.AiSentenceCompleter
import com.typefree.ime.ime.predict.EnglishWordSuggester
import com.typefree.ime.ime.predict.PassiveCalculatorHelper
import com.typefree.ime.ime.predict.PredictionCoordinator
import com.typefree.ime.ime.predict.PredictionStore
import com.typefree.ime.ime.predict.StaticPredictor
import com.typefree.ime.network.AiPipelineEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

interface ImeHostCallbacks {
    val scope: CoroutineScope
    val repository: AppRepository
    val aiEngine: AiPipelineEngine
    val stateFlow: MutableStateFlow<ImeUiState>

    fun currentInputConnection(): InputConnection?
    fun performKeyFeedback(strong: Boolean = false)
    fun performHaptic(strong: Boolean = false)
    fun showQuickActionToast(message: String)

    fun commitDirectText(
        text: String,
        recordUndo: Boolean,
        markManualEdit: Boolean = false,
        playFeedback: Boolean = true
    )

    fun pushUndoSnapshot(snapshot: UndoSnapshot?)
    fun peekTopUndoSnapshot(): UndoSnapshot?
    fun recordManualEditTouch()
    fun tryAutoLearnFromRecentEdit()
    fun onDictationCommittedForAutoLearn(fullBufferAfterCommit: String)
    fun clearAutoLearnBaseline()
    fun currentEditorFieldId(): Int = 0

    fun readSelectedTextSafely(): String
    fun readSurroundingBeforeCursor(maxChars: Int): String
    fun readSurroundingAfterCursor(maxChars: Int): String = ""
    fun currentTargetPackage(): String = ""
    fun currentChatContextForSessionCache(): String = ""
    fun isPasswordField(): Boolean = false
    fun readFullEditorTextSafely(): String
    fun readSystemClipboardText(): String
    fun syncSystemClipboardIfNeeded(allowFreshBanner: Boolean)
    fun copyTextToClipboard(text: String) {}

    fun archiveWavForHistory(wavFile: File, retention: HistoryRetention): File
    fun getLastRecordingWavFile(): File
    fun hasRetryWavFile(): Boolean
}

/**
 * Controller encapsulating QWERTY, Xiaohe Yinxing ([FlypyInputEngine]), Rime ([InputEngine]),
 * L1/L2/L3 prediction strip ([PredictionCoordinator]), punctuation shortcuts, and editor actions.
 */
class TypingController(
    private val host: ImeHostCallbacks,
    private val defaultRimeEngine: RimeInputEngine? = null,
    val predictionStore: PredictionStore = PredictionStore.fromContextOrInMemory { host as? Context },
    val staticPredictor: StaticPredictor = StaticPredictor(),
    aiSentenceCompleter: AiSentenceCompleter? = null,
    predictionIdleDismissMs: Long = PredictionCoordinator.DEFAULT_IDLE_DISMISS_MS,
    private val settingsOverride: (() -> AppSettings)? = null
) {
    val userMemory: UnifiedUserMemory by lazy {
        val ctx = host as? Context
        if (ctx != null) UnifiedUserMemory(ctx) else UnifiedUserMemory(InMemoryUserMemoryStore())
    }
    val sessionCacheExtractor: SessionCacheContextExtractor = SessionCacheContextExtractor()
    val touchSpatialCalibrator: TouchSpatialCalibrator = TouchSpatialCalibrator()
    val localReplayCollector: LocalReplayCollector? by lazy {
        (host as? Context)?.let { ctx ->
            LocalReplayCollector(
                context = ctx,
                enabledProvider = { safeSettings().v2ReplayCollectorEnabled }
            )
        }
    }
    val symSpellEnglishEngine: SymSpellEnglishEngine = SymSpellEnglishEngine()
    var l2ArbiterCoordinator: L2ArbiterCoordinator? = null
    var nativeEngineV2: Flypy14NativeEngineV2? = null
    var engineRouter: EngineRouter? = null

    private val dynamicCloudProvider: CloudCandidateProvider by lazy {
        HttpCloudCandidateProvider(
            endpointUrlProvider = { safeSettings().v2CloudCandidateEndpoint },
            enabledProvider = { safeSettings().v2CloudCandidatesEnabled },
            passwordFieldProvider = {
                host.isPasswordField() || ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)
            }
        )
    }

    internal fun activeRimeDelegate(): RimeInputEngine? = when (val e = activeEngine) {
        is RimeInputEngine -> e
        is EngineRouter -> if (!e.isV2Active()) e.classicEngine else null
        else -> null
    }

    internal fun activeV2Delegate(): Flypy14NativeEngineV2? = when (val e = activeEngine) {
        is Flypy14NativeEngineV2 -> e
        is EngineRouter -> if (e.isV2Active()) e.v2Engine else null
        else -> null
    }

    internal fun classicRimeEngineOrNull(): RimeInputEngine? = when (val e = activeEngine) {
        is RimeInputEngine -> e
        is EngineRouter -> e.classicEngine
        else -> null
    }

    fun attachEngineRouter(
        classicEngine: RimeInputEngine,
        v2Engine: Flypy14NativeEngineV2
    ): EngineRouter {
        bindContextReranking(classicEngine)
        v2Engine.settingsProvider = ::safeSettings
        v2Engine.allowPersonalization = ::canReadSurroundingContext
        v2Engine.precedingContextProvider = {
            if (canReadSurroundingContext()) host.readSurroundingBeforeCursor(300) else ""
        }
        v2Engine.afterContextProvider = {
            if (canReadSurroundingContext()) host.readSurroundingAfterCursor(32) else ""
        }
        v2Engine.chatContextProvider = {
            if (canReadSurroundingContext()) host.currentChatContextForSessionCache() else ""
        }
        v2Engine.targetPackageProvider = {
            if (canReadSurroundingContext()) host.currentTargetPackage() else ""
        }
        v2Engine.passwordFieldProvider = {
            host.isPasswordField() || ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)
        }
        v2Engine.deviceHealthyForL2Provider = {
            val ctx = host as? Context
            val arbiter = l2ArbiterCoordinator
            if (ctx != null && arbiter != null) arbiter.isDeviceHealthyForL2(ctx) else true
        }
        nativeEngineV2 = v2Engine
        Flypy14TapTelemetryRelay.listener = { keyId, normX, normY ->
            nativeEngineV2?.recordNormalizedTap(keyId, normX, normY)
        }
        val router = EngineRouter(
            classicEngine = classicEngine,
            v2Engine = v2Engine,
            settingsProvider = ::safeSettings
        )
        router.onAsyncCandidatesUpdated = {
            host.scope.launch(Dispatchers.Main.immediate) {
                syncEngineStateToUi()
            }
        }
        engineRouter = router
        rimeInputEngine = router
        return router
    }

    fun createDefaultNativeEngineV2(
        initialScheme: InputScheme = safeSettings().inputScheme
    ): Flypy14NativeEngineV2 {
        return Flypy14NativeEngineV2(
            initialScheme = initialScheme,
            userMemory = userMemory,
            sessionCacheExtractor = sessionCacheExtractor,
            spatialCalibrator = touchSpatialCalibrator,
            replayCollector = localReplayCollector,
            l2Arbiter = l2ArbiterCoordinator,
            cloudProviderProvider = {
                val s = safeSettings()
                if (s.v2CloudCandidatesEnabled && s.v2CloudCandidateEndpoint.isNotBlank()) {
                    dynamicCloudProvider
                } else {
                    NoOpCloudCandidateProvider
                }
            },
            scope = host.scope
        )
    }

    fun freezeActiveEngineCandidates() {
        when (val e = activeEngine) {
            is EngineRouter -> e.freezeCandidates()
            is Flypy14NativeEngineV2 -> e.freezeCandidates()
            is RimeInputEngine -> e.freezeCandidates()
        }
    }

    fun onUiFrameRendered(rawCode: String, candidates: List<com.typefree.ime.ime.flypy.FlypyCandidate>) {
        when (val e = activeEngine) {
            is EngineRouter -> e.onUiFrameRendered(rawCode, candidates)
            is Flypy14NativeEngineV2 -> e.onUiFrameRendered(rawCode, candidates)
            is RimeInputEngine -> e.onUiFrameRendered(rawCode, candidates)
        }
    }

    fun onEditorFocusOrCursorSettled(clearSessionBefore: Boolean = false) {
        nativeEngineV2?.refreshSessionContext(clearBefore = clearSessionBefore)
        if (!isComposing && canReadSurroundingContext()) {
            val before = host.readSurroundingBeforeCursor(64)
            if (before.isNotEmpty()) {
                predictionCoordinator.onEditorContextSettled(before, isComposing = false)
            }
        }
    }

    fun pinCandidate(word: String): Boolean {
        val clean = word.trim()
        if (clean.isEmpty() || !canReadSurroundingContext()) return false
        val v2 = activeV2Delegate() ?: nativeEngineV2
        val ok = if (v2 != null) {
            v2.pinCandidate(clean)
        } else {
            userMemory.setPinOrBlock("", clean, UnifiedUserMemory.PIN_STATE_PINNED, incognito = false) != null
        }
        if (ok) syncEngineStateToUi()
        return ok
    }

    fun unpinCandidate(word: String): Boolean {
        val clean = word.trim()
        if (clean.isEmpty() || !canReadSurroundingContext()) return false
        val v2 = activeV2Delegate() ?: nativeEngineV2
        val ok = if (v2 != null) {
            v2.unpinCandidate(clean)
        } else {
            userMemory.setPinOrBlock("", clean, UnifiedUserMemory.PIN_STATE_NORMAL, incognito = false) != null
        }
        if (ok) syncEngineStateToUi()
        return ok
    }

    fun blockCandidate(word: String): Boolean {
        val clean = word.trim()
        if (clean.isEmpty() || !canReadSurroundingContext()) return false
        val v2 = activeV2Delegate() ?: nativeEngineV2
        val ok = if (v2 != null) {
            v2.blockCandidate(clean)
        } else {
            userMemory.setPinOrBlock("", clean, UnifiedUserMemory.PIN_STATE_BLOCKED, incognito = false) != null
        }
        if (ok) syncEngineStateToUi()
        return ok
    }
    private val contextMatchScorer: ContextMatchScorer by lazy {
        CandidateContextReranker.defaultScorer(
            predictionStore = predictionStore,
            staticPredictor = staticPredictor
        )
    }

    private fun canReadSurroundingContext(): Boolean {
        val curr = host.stateFlow.value
        val settings = safeSettings()
        return !isIncognitoMode &&
            !curr.isIncognitoMode &&
            !settings.manualIncognitoMode &&
            !ImeLogic.isPasswordEditorInputType(curr.currentInputType)
    }

    private fun bindContextReranking(engine: RimeInputEngine) {
        engine.allowPersonalization = ::canReadSurroundingContext
        engine.validateContextOnWorker = false
        engine.contextMatchScorer = contextMatchScorer
        engine.contextPrevWordsProvider = {
            predictionCoordinator.secondLastCommittedWord to predictionCoordinator.lastCommittedWord
        }
        engine.surroundingContextProvider = {
            if (canReadSurroundingContext()) {
                host.readSurroundingBeforeCursor(CandidateContextReranker.MAX_NEURAL_CONTEXT_CHARS)
            } else {
                ""
            }
        }
        engine.onAsyncCandidatesUpdated = {
            host.scope.launch(Dispatchers.Main.immediate) {
                syncEngineStateToUi()
            }
        }
    }

    fun onAppContextChanged(packageName: String) {
        classicRimeEngineOrNull()
            ?.contextReranker
            ?.domainHeatTracker
            ?.onAppContextChanged(packageName)
        nativeEngineV2?.refreshSessionContext(clearBefore = true)
    }

    private val fallbackRimeEngine: RimeInputEngine by lazy {
        (defaultRimeEngine ?: RimeInputEngine()).also(::bindContextReranking)
    }
    var isIncognitoMode: Boolean = false
        private set

    var rimeInputEngine: InputEngine? = null
        set(value) {
            field = value
            value?.setIncognitoMode(isIncognitoMode)
            (value as? RimeInputEngine)?.let(::bindContextReranking)
            if (value is EngineRouter) {
                engineRouter = value
                nativeEngineV2 = value.v2Engine
            }
        }

    var isRimeReady: Boolean = false

    val englishWordSuggester: EnglishWordSuggester = EnglishWordSuggester()
    val englishSmartTyper: EnglishSmartTyper = EnglishSmartTyper()
    var reverseLookupMapProvider: () -> Map<String, List<String>> = { emptyMap() }
    var onSaveUserPhrase: ((word: String, code: String) -> Unit)? = null
    var onUndoRequested: (() -> Unit)? = null
    private class PendingFlypy14ClearUndo(
        val token: Long,
        val sessionToken: Int,
        val editorFieldId: Int,
        val expiresAtElapsedRealtimeMs: Long,
        val engine: RimeInputEngine,
        val restore: () -> Boolean
    )

    internal var elapsedRealtimeProvider: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }
            .getOrElse { System.nanoTime() / 1_000_000L }
    }

    private var lastCommittedForRepeat: String = ""
    private var lastCommitDuringDispatch: String = ""
    private var pendingFlypy14ClearUndo: PendingFlypy14ClearUndo? = null
    private var flypy14ClearUndoExpiryJob: Job? = null
    private var flypy14ClearUndoSeq: Long = 0L

    private fun isSensitiveOrIncognito(curr: ImeUiState): Boolean {
        val settings = safeSettings()
        return isIncognitoMode ||
            curr.isIncognitoMode ||
            ImeLogic.isIncognitoImeOptions(
                imeOptions = curr.currentImeOptions,
                inputType = curr.currentInputType,
                manualIncognitoMode = settings.manualIncognitoMode
            )
    }

    private fun isFlypy14Active(curr: ImeUiState, engine: RimeInputEngine?): Boolean {
        return engine != null &&
            curr.tabMode == KeyboardTabMode.QWERTY &&
            curr.isFlypyChineseMode &&
            curr.activeInputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 &&
            engine.inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
    }

    fun captureFlypy14VoiceComposingState(): Flypy14VoiceGuard.ComposingState {
        val curr = host.stateFlow.value
        val engine = activeRimeDelegate()
        val v2Engine = activeV2Delegate()
        val engineState = activeEngine.state.value
        val isFlypy14 = curr.tabMode == KeyboardTabMode.QWERTY &&
            curr.isFlypyChineseMode &&
            curr.activeInputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 &&
            (engine == null || engine.inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)
        val rawCode = engineState.rawCode
        val composing = engineState.isComposing && rawCode.isNotEmpty()
        val page = engine?.syllableBrowse
        val revision = v2Engine?.flypy14InputRevision ?: engine?.flypy14InputRevision ?: curr.flypy14InputRevision
        val locked = page?.locked ?: engineState.lockedSyllables
        val active = page?.selected ?: engineState.activeSyllable
        return Flypy14VoiceGuard.ComposingState(
            isFlypy14Active = isFlypy14,
            isComposing = composing,
            inputRevision = revision,
            rawCode = rawCode,
            lockedSyllables = locked,
            activeSyllable = active
        )
    }

    fun invalidateFlypy14ClearUndo() {
        flypy14ClearUndoExpiryJob?.cancel()
        flypy14ClearUndoExpiryJob = null
        val hadPending = pendingFlypy14ClearUndo != null
        pendingFlypy14ClearUndo = null
        if (hadPending || host.stateFlow.value.canUndoFlypy14Clear) {
            host.stateFlow.update { prev ->
                if (prev.canUndoFlypy14Clear) prev.copy(canUndoFlypy14Clear = false) else prev
            }
        }
    }

    private fun armFlypy14ClearUndo(
        engine: RimeInputEngine,
        sessionToken: Int,
        editorFieldId: Int,
        restore: () -> Boolean
    ) {
        val token = ++flypy14ClearUndoSeq
        val expiresAtElapsedRealtimeMs = elapsedRealtimeProvider() + FLYPY14_CLEAR_UNDO_TIMEOUT_MS
        pendingFlypy14ClearUndo = PendingFlypy14ClearUndo(
            token = token,
            sessionToken = sessionToken,
            editorFieldId = editorFieldId,
            expiresAtElapsedRealtimeMs = expiresAtElapsedRealtimeMs,
            engine = engine,
            restore = restore
        )
        host.stateFlow.update { prev ->
            if (prev.canUndoFlypy14Clear) prev else prev.copy(canUndoFlypy14Clear = true)
        }
        flypy14ClearUndoExpiryJob?.cancel()
        flypy14ClearUndoExpiryJob = host.scope.launch {
            delay(FLYPY14_CLEAR_UNDO_TIMEOUT_MS)
            if (pendingFlypy14ClearUndo?.token == token) {
                invalidateFlypy14ClearUndo()
            }
        }
    }

    val aiCompleter: AiSentenceCompleter = aiSentenceCompleter ?: AiSentenceCompleter(
        scope = host.scope,
        executor = { settings, activeStyle, contextBeforeCursor, targetAppName ->
            host.aiEngine.completeSentence(
                settings = settings,
                activeStyle = activeStyle,
                contextBeforeCursor = contextBeforeCursor,
                targetAppName = targetAppName,
                onTokenUsage = { usage, modelName ->
                    val stateSnap = host.stateFlow.value
                    val isIncognito = stateSnap.isIncognitoMode ||
                        settings.manualIncognitoMode ||
                        ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType)
                    if (!isIncognito && settings.inputStatsEnabled) {
                        runCatching {
                            host.repository.dailyStatsStore.recordTokenUsage(
                                usage = usage,
                                modelName = modelName,
                                featureKey = TokenFeatureKeys.SENTENCE_COMPLETION,
                                enabled = true,
                                incognito = false
                            )
                        }
                    }
                }
            )
        }
    )

    val predictionCoordinator: PredictionCoordinator = PredictionCoordinator(
        scope = host.scope,
        stateFlow = host.stateFlow,
        settingsProvider = ::safeSettings,
        activeStyleResolver = { pkg, inputType ->
            runCatching { host.repository.resolveActiveStyle(pkg, inputType).first }
                .getOrElse { DefaultPresets.defaultStyles().first() }
        },
        surroundingTextReader = { maxChars -> host.readSurroundingBeforeCursor(maxChars) },
        predictionStore = predictionStore,
        staticPredictor = staticPredictor,
        aiSentenceCompleter = aiCompleter,
        idleDismissMs = predictionIdleDismissMs,
        domainHeatScorer = { word ->
            classicRimeEngineOrNull()
                ?.contextReranker
                ?.domainHeatTracker
                ?.scoreBoostFor(word)
                ?: 0
        },
        neuralSentenceScorer = com.typefree.ime.ime.engine.NeuralSentenceScorer { ctx, cands ->
            classicRimeEngineOrNull()
                ?.neuralSentenceScorer
                ?.scoreSentences(ctx, cands)
                ?: FloatArray(0)
        },
        neuralAsyncDispatcher = { task ->
            val dispatcher = classicRimeEngineOrNull()?.effectivePredictNeuralDispatcher()
            if (dispatcher != null) {
                dispatcher.invoke(task)
            } else {
                task.run()
            }
        },
        nativePhrasePredictor = { ctx, maxResults, incognito ->
            if (incognito) {
                emptyList()
            } else {
                activeV2Delegate()?.predictNextPhrases(ctx, maxResults).orEmpty()
            }
        }
    )

    private fun safeSettings(): AppSettings {
        return settingsOverride?.invoke()
            ?: runCatching { host.repository.settings.value }.getOrDefault(AppSettings())
    }

    val activeEngine: InputEngine
        get() = rimeInputEngine ?: fallbackRimeEngine

    val activeAllowsAutoLearn: Boolean
        get() = true

    val isDictionaryLoaded: Boolean
        get() = isRimeReady

    val isComposing: Boolean
        get() = activeEngine.state.value.isComposing

    fun updateSnippets(snippets: List<SnippetEntry>) {
        activeEngine.updateSnippets(snippets)
        if (isComposing) {
            syncEngineStateToUi()
        }
    }

    fun setIncognitoMode(incognito: Boolean) {
        isIncognitoMode = incognito
        if (incognito) {
            invalidateFlypy14ClearUndo()
        }
        activeEngine.setIncognitoMode(incognito)
        predictionCoordinator.setIncognitoMode(incognito)
    }

    fun setFixedCandidateOrder(fixedOrder: Boolean?) {
        activeEngine.setFixedCandidateOrder(fixedOrder)
    }

    fun resetComposing() {
        invalidateFlypy14ClearUndo()
        activeEngine.clear()
        englishSmartTyper.resetSession()
        predictionCoordinator.onPanelSwitched()
        syncEngineStateToUi()
        refreshEnglishAutoCapState()
    }

    fun clearComposing(): Boolean {
        invalidateFlypy14ClearUndo()
        val wasComposing = isComposing
        if (!wasComposing) return false
        activeEngine.clear()
        predictionCoordinator.dismissPredictions(resetChain = false)
        syncEngineStateToUi()
        return true
    }

    private var committingEngineResult: Boolean = false

    private fun cancelSelectionHistoryUndo() {
        classicRimeEngineOrNull()?.selectionHistory?.cancelUndo()
    }

    fun recordExternalCommit(text: String) {
        if (text.isNotEmpty()) {
            invalidateFlypy14ClearUndo()
        }
        if (!committingEngineResult && text.isNotEmpty()) {
            cancelSelectionHistoryUndo()
        }
        if (text.isNotBlank()) {
            lastCommittedForRepeat = text
            lastCommitDuringDispatch = text
            activeEngine.recordExternalCommit(text)
        }
    }

    private fun canRecordInputStats(): Boolean {
        val curr = host.stateFlow.value
        val settings = safeSettings()
        return settings.inputStatsEnabled &&
            !settings.manualIncognitoMode &&
            !isIncognitoMode &&
            !curr.isIncognitoMode &&
            !ImeLogic.isPasswordEditorInputType(curr.currentInputType)
    }

    private fun recordKeyboardCommitIfEligible(text: String) {
        if (text.isBlank() || !canRecordInputStats()) return
        val curr = host.stateFlow.value
        val settings = safeSettings()
        runCatching {
            host.repository.dailyStatsStore.recordKeyboardCommit(
                charCount = text.length,
                schemeKey = SchemeStatsKeys.fromInputScheme(
                    scheme = settings.inputScheme,
                    isChineseMode = curr.isFlypyChineseMode
                ),
                appName = curr.targetAppName
            )
        }
    }

    private fun recordSnippetHitIfEligible(savedChars: Int) {
        if (savedChars <= 0 || !canRecordInputStats()) return
        runCatching {
            host.repository.dailyStatsStore.recordSnippetHit(savedChars = savedChars)
        }
    }

    private fun recordPredictionHitIfEligible(savedKeys: Int) {
        if (savedKeys <= 0 || !canRecordInputStats()) return
        runCatching {
            host.repository.dailyStatsStore.recordPredictionHit(savedKeys = savedKeys)
        }
    }

    private fun detectAndRecordSnippetHitIfMatched(prevCode: String, committedText: String) {
        if (committedText.isEmpty() || committedText == "/") return
        if (!(prevCode.startsWith("/") || prevCode.startsWith(";"))) return
        if (!canRecordInputStats()) return
        val snippets = safeSettings().snippets
        if (snippets.isEmpty()) return
        val matched = snippets.firstOrNull { entry ->
            if (!entry.enabled || entry.content.isBlank()) return@firstOrNull false
            val normCode = SnippetMatcher.normalizeFlypyCode(entry.flypyCode)
            if (normCode.isEmpty()) return@firstOrNull false
            val codeMatches = prevCode == "/" ||
                normCode.startsWith(prevCode) ||
                (prevCode.startsWith(";") && normCode.startsWith("/${prevCode.removePrefix(";")}"))
            codeMatches && (committedText == entry.content || committedText.startsWith(entry.content))
        } ?: return
        val savedChars = (matched.content.length - prevCode.length).coerceAtLeast(1)
        recordSnippetHitIfEligible(savedChars)
    }

    fun syncEngineStateToUi() {
        val engineState = activeEngine.state.value
        val rimeEngine = activeRimeDelegate()
        val v2Engine = activeV2Delegate()
        val page = rimeEngine?.syllableBrowse
        val revision = v2Engine?.flypy14InputRevision ?: rimeEngine?.flypy14InputRevision ?: 0L
        val pinnedWords = v2Engine?.pinnedWordsForCurrentCandidates() ?: emptySet()
        val code = engineState.rawCode
        val preedit = engineState.preedit.ifEmpty { code }
        val cands = engineState.candidates
        val scheme = safeSettings().inputScheme
        val pendingUndo = pendingFlypy14ClearUndo
        if (pendingUndo != null &&
            (engineState.isComposing ||
                scheme != InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 ||
                elapsedRealtimeProvider() >= pendingUndo.expiresAtElapsedRealtimeMs)
        ) {
            invalidateFlypy14ClearUndo()
        }
        val canUndoClear = pendingFlypy14ClearUndo != null &&
            !engineState.isComposing &&
            scheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14
        val browseBaseCode = if (scheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 && engineState.isComposing) {
            page?.code ?: code
        } else {
            ""
        }
        host.stateFlow.update { prev ->
            prev.copy(
                flypyComposingCode = code,
                flypy14BrowseBaseCode = browseBaseCode,
                preeditDisplay = preedit,
                t9Syllables = page?.options ?: engineState.t9Syllables,
                lockedSyllables = page?.locked ?: engineState.lockedSyllables,
                activeSyllable = page?.selected ?: engineState.activeSyllable,
                hasNextSyllable = page != null && engineState.t9Syllables.isNotEmpty(),
                flypyCandidates = cands,
                pinnedWordsForCurrentCode = pinnedWords,
                flypy14InputRevision = revision,
                canUndoFlypy14Clear = canUndoClear,
                hasMoreCandidates = engineState.hasMore,
                isOrqDateActive = engineState.isOrqDateActive,
                orqDateOffsetDays = engineState.orqDateOffsetDays,
                activeInputScheme = scheme,
                isRimeDeploying = if (v2Engine != null) false else (scheme.usesRime && !isRimeReady && rimeInputEngine != null),
                passiveMathResult = if (engineState.isComposing) null else prev.passiveMathResult,
                passiveMathExpression = if (engineState.isComposing) null else prev.passiveMathExpression,
                passiveMathEndsWithEquals = if (engineState.isComposing) false else prev.passiveMathEndsWithEquals,
                englishSuggestions = if (engineState.isComposing) emptyList() else prev.englishSuggestions,
                englishSuggestionReplaceLength = if (engineState.isComposing) 0 else prev.englishSuggestionReplaceLength,
                isFlypyCandidateSheetExpanded = prev.isFlypyCandidateSheetExpanded && engineState.isComposing &&
                    (cands.isNotEmpty() || page != null || engineState.t9Syllables.isNotEmpty())
            )
        }
    }

    fun handleEngineResult(result: EngineResult) {
        when (result) {
            EngineResult.Consumed -> {
                syncEngineStateToUi()
                if (isComposing) {
                    predictionCoordinator.onComposingStarted()
                } else {
                    predictionCoordinator.dismissPredictions(resetChain = false)
                }
            }
            EngineResult.PassThrough -> {
                syncEngineStateToUi()
                if (isComposing) {
                    predictionCoordinator.onComposingStarted()
                } else {
                    predictionCoordinator.dismissPredictions(resetChain = false)
                }
            }
            is EngineResult.Commit -> {
                val stillComposing = result.remainComposing || isComposing
                syncEngineStateToUi()
                if (result.text.isNotEmpty()) {
                    val markManual = activeAllowsAutoLearn
                    committingEngineResult = true
                    try {
                        host.commitDirectText(
                            text = result.text,
                            recordUndo = true,
                            markManualEdit = markManual,
                            playFeedback = false
                        )
                    } finally {
                        committingEngineResult = false
                    }
                    if (!markManual) {
                        recordKeyboardCommitIfEligible(result.text)
                    }
                    onCommittedTextForPhraseTracking(result.text)
                    predictionCoordinator.onWordCommitted(
                        committedText = result.text,
                        isComposing = stillComposing
                    )
                    if (!stillComposing) {
                        refreshPassiveMathSuggestion()
                    }
                } else if (stillComposing) {
                    predictionCoordinator.onComposingStarted()
                } else {
                    predictionCoordinator.dismissPredictions(resetChain = false)
                }
            }
        }
    }

    fun stepOrqDate(deltaDays: Int) = Unit

    fun handleKeyGesture(binding: KeyGestureBinding) {
        if (!binding.isEnabled) return
        when (binding.type) {
            KeyGestureActionType.NONE -> Unit
            KeyGestureActionType.COMMIT_TEXT -> {
                if (binding.text.isNotEmpty()) {
                    commitSecondarySymbol(binding.text)
                }
            }
            KeyGestureActionType.COMMIT_PAIRED -> {
                commitPairedSymbol(binding.text, binding.rightText)
            }
            KeyGestureActionType.UNDO_LAST -> {
                onUndoRequested?.invoke()
            }
            KeyGestureActionType.REPEAT_LAST -> {
                repeatLastCommittedText()
            }
            KeyGestureActionType.EDITOR_SHORTCUT -> {
                binding.editorShortcut?.let(::handleEditorShortcutAction)
            }
        }
    }

    fun repeatLastCommittedText() {
        invalidateFlypy14ClearUndo()
        if (isComposing) {
            flushFlypyComposing()
        }
        val last = lastCommittedForRepeat.ifEmpty { null }
            ?: return
        host.commitDirectText(
            text = last,
            recordUndo = true,
            markManualEdit = false,
            playFeedback = true
        )
        onCommittedTextForPhraseTracking(last)
        refreshPassiveMathSuggestion()
    }

    fun triggerSwipeUpPeriodSlash() {
        val curr = host.stateFlow.value
        if (curr.tabMode == KeyboardTabMode.QWERTY && curr.isFlypyChineseMode && !isComposing) {
            commitQwertyChar("/")
        } else {
            commitSecondarySymbol("/")
        }
    }

    fun refreshPassiveMathSuggestion() {
        val curr = host.stateFlow.value
        if (isComposing ||
            curr.tabMode != KeyboardTabMode.QWERTY ||
            !safeSettings().passiveCalculatorEnabled ||
            ImeLogic.isPasswordEditorInputType(curr.currentInputType)
        ) {
            if (curr.passiveMathResult != null || curr.passiveMathExpression != null || curr.passiveMathEndsWithEquals) {
                host.stateFlow.update {
                    it.copy(
                        passiveMathResult = null,
                        passiveMathExpression = null,
                        passiveMathEndsWithEquals = false
                    )
                }
            }
            return
        }
        val before = host.readSurroundingBeforeCursor(64)
        val helperRes = PassiveCalculatorHelper.evaluateTrailing(before)
        val coreRes = if (helperRes != null) {
            SafeMathEvaluator.detectTrailingExpression(before)
        } else {
            null
        }
        val nextResult = coreRes?.formattedResult ?: helperRes?.formattedResult
        val nextExpr = coreRes?.expression ?: helperRes?.expression
        val nextEndsWithEquals = coreRes?.endsWithEquals ?: helperRes?.endsWithEquals ?: false
        if (curr.passiveMathResult != nextResult ||
            curr.passiveMathExpression != nextExpr ||
            curr.passiveMathEndsWithEquals != nextEndsWithEquals
        ) {
            host.stateFlow.update {
                it.copy(
                    passiveMathResult = nextResult,
                    passiveMathExpression = nextExpr,
                    passiveMathEndsWithEquals = nextEndsWithEquals
                )
            }
        }
    }

    fun selectPassiveMath(result: String) {
        val clean = result.trim().removePrefix("=").trim()
        if (clean.isEmpty()) return
        invalidateFlypy14ClearUndo()
        val stateEndsWithEquals = host.stateFlow.value.passiveMathEndsWithEquals
        val tail = host.readSurroundingBeforeCursor(4).trimEnd()
        val alreadyHasEquals = stateEndsWithEquals || tail.endsWith('=') || tail.endsWith('＝')
        val textToCommit = if (alreadyHasEquals) clean else "=$clean"
        host.stateFlow.update {
            it.copy(
                passiveMathResult = null,
                passiveMathExpression = null,
                passiveMathEndsWithEquals = false
            )
        }
        host.commitDirectText(
            text = textToCommit,
            recordUndo = true,
            markManualEdit = false,
            playFeedback = true
        )
    }

    fun refreshEnglishWordSuggestions() {
        val curr = host.stateFlow.value
        if (curr.tabMode != KeyboardTabMode.QWERTY ||
            curr.isFlypyChineseMode ||
            !safeSettings().englishModeWordSuggestionEnabled ||
            ImeLogic.isPasswordEditorInputType(curr.currentInputType)
        ) {
            if (curr.englishSuggestions.isNotEmpty() || curr.englishSuggestionReplaceLength != 0) {
                host.stateFlow.update {
                    it.copy(englishSuggestions = emptyList(), englishSuggestionReplaceLength = 0)
                }
            }
            return
        }
        val before = host.readSurroundingBeforeCursor(32)
        val suggestion = englishWordSuggester.suggestForBeforeCursor(before, limit = 6)
        val trailingToken = before.takeLastWhile { it in 'a'..'z' || it in 'A'..'Z' }
        val nextWords: List<String>
        val nextReplace: Int
        if (trailingToken.isNotEmpty()) {
            val sym = symSpellEnglishEngine.suggest(trailingToken, maxResults = 6)
            val merged = LinkedHashSet<String>(8)
            suggestion?.suggestions?.forEach { merged.add(it) }
            sym.forEach { merged.add(it) }
            nextWords = merged.take(6)
            nextReplace = suggestion?.replaceLength ?: trailingToken.length
        } else if (before.endsWith(" ")) {
            val prevWord = before.trimEnd().takeLastWhile { it in 'a'..'z' || it in 'A'..'Z' }
            nextWords = if (prevWord.isNotEmpty()) {
                symSpellEnglishEngine.predictNextEnglish(prevWord, maxResults = 4)
            } else {
                emptyList()
            }
            nextReplace = 0
        } else {
            nextWords = suggestion?.suggestions.orEmpty()
            nextReplace = suggestion?.replaceLength ?: 0
        }
        if (curr.englishSuggestions != nextWords || curr.englishSuggestionReplaceLength != nextReplace) {
            host.stateFlow.update {
                it.copy(
                    englishSuggestions = nextWords,
                    englishSuggestionReplaceLength = nextReplace
                )
            }
        }
    }

    fun selectEnglishSuggestion(word: String) {
        val clean = word.trim()
        if (clean.isEmpty()) return
        invalidateFlypy14ClearUndo()
        val replaceLen = host.stateFlow.value.englishSuggestionReplaceLength
        host.stateFlow.update {
            it.copy(englishSuggestions = emptyList(), englishSuggestionReplaceLength = 0)
        }
        host.performKeyFeedback(strong = false)
        val ic = host.currentInputConnection()
        if (ic != null) {
            ic.beginBatchEdit()
            if (replaceLen > 0) {
                ic.deleteSurroundingText(replaceLen, 0)
            }
            ic.commitText("$clean ", 1)
            ic.endBatchEdit()
            recordExternalCommit(clean)
            val netAddedChars = (clean.length - replaceLen).coerceAtLeast(0)
            if (netAddedChars > 0) {
                recordKeyboardCommitIfEligible(clean.takeLast(netAddedChars))
            }
            host.recordManualEditTouch()
        } else {
            host.commitDirectText(
                text = "$clean ",
                recordUndo = true,
                markManualEdit = true,
                playFeedback = false
            )
        }
        englishSmartTyper.onRegularInputCommitted()
        refreshPassiveMathSuggestion()
        refreshEnglishAutoCapState()
    }

    fun refreshEnglishAutoCapState(overrideBeforeCursor: String? = null) {
        val curr = host.stateFlow.value
        val settings = safeSettings()
        val shouldCap = if (curr.tabMode != KeyboardTabMode.QWERTY || curr.isFlypyChineseMode) {
            false
        } else {
            val before = overrideBeforeCursor ?: host.readSurroundingBeforeCursor(32)
            EnglishSmartTyper.shouldAutoCapitalize(
                textBeforeCursor = before,
                inputType = curr.currentInputType,
                imeOptions = curr.currentImeOptions,
                isChineseMode = false,
                englishAutoCapEnabled = settings.englishAutoCap
            )
        }
        if (curr.englishAutoCapActive != shouldCap) {
            host.stateFlow.update { it.copy(englishAutoCapActive = shouldCap) }
        }
    }

    private fun tryCommitEnglishAutoCorrectDelimiter(delimiter: String): Boolean {
        val curr = host.stateFlow.value
        if (curr.tabMode != KeyboardTabMode.QWERTY || curr.isFlypyChineseMode) {
            englishSmartTyper.resetSession()
            return false
        }
        val settings = safeSettings()
        val before = host.readSurroundingBeforeCursor(48)
        val commit = englishSmartTyper.onCommitDelimiter(
            textBeforeCursor = before,
            delimiter = delimiter,
            inputType = curr.currentInputType,
            imeOptions = curr.currentImeOptions,
            isChineseMode = false,
            englishAutoCorrectEnabled = settings.englishAutoCorrect
        ) ?: return false

        val ic = host.currentInputConnection() ?: run {
            englishSmartTyper.resetSession()
            return false
        }
        host.performKeyFeedback(strong = false)
        try {
            ic.beginBatchEdit()
            if (commit.deleteBeforeLength > 0) {
                ic.deleteSurroundingText(commit.deleteBeforeLength, 0)
            }
            ic.commitText(commit.textToCommit, 1)
            ic.endBatchEdit()
            recordExternalCommit(commit.replacementText)
            host.recordManualEditTouch()
        } catch (_: Exception) {
            englishSmartTyper.resetSession()
            return false
        }
        val updatedBefore = before.dropLast(commit.deleteBeforeLength.coerceAtMost(before.length)) + commit.textToCommit
        refreshEnglishWordSuggestions()
        refreshPassiveMathSuggestion()
        refreshEnglishAutoCapState(overrideBeforeCursor = updatedBefore)
        return true
    }

    fun togglePhraseRecording() {
        val curr = host.stateFlow.value
        val nextRecording = !curr.isPhraseRecording
        host.performKeyFeedback(strong = false)
        host.stateFlow.update {
            it.copy(
                isPhraseRecording = nextRecording,
                recordedPhraseBuffer = "",
                recordedPhraseCode = null,
                isToolPanelOpen = if (nextRecording) false else it.isToolPanelOpen,
                isToolPanelHeightExpanded = if (nextRecording) false else it.isToolPanelHeightExpanded
            )
        }
        host.showQuickActionToast(
            if (nextRecording) "🎙️ 造词模式已开启，连续打字后点击顶部芯片保存" else "造词模式已关闭"
        )
    }

    fun onL2PhraseSuggestion(suggestion: PhraseSuggestion?) {
        if (suggestion == null) {
            host.stateFlow.update {
                it.copy(l2PhraseSuggestionWord = null, l2PhraseSuggestionCode = null)
            }
            return
        }
        val curr = host.stateFlow.value
        if (!safeSettings().phraseSuggestionL2Enabled ||
            isIncognitoMode ||
            curr.isIncognitoMode ||
            ImeLogic.isPasswordEditorInputType(curr.currentInputType) ||
            curr.isPhraseRecording
        ) {
            return
        }
        host.stateFlow.update {
            it.copy(
                l2PhraseSuggestionWord = suggestion.word,
                l2PhraseSuggestionCode = suggestion.code
            )
        }
    }

    fun onExternalCommittedTextForV362(committedText: String) {
        onCommittedTextForPhraseTracking(committedText)
        refreshPassiveMathSuggestion()
    }

    fun onCommittedTextForPhraseTracking(committedText: String) {
        val curr = host.stateFlow.value
        if (!curr.isPhraseRecording) return
        if (isIncognitoMode || curr.isIncognitoMode || ImeLogic.isPasswordEditorInputType(curr.currentInputType)) {
            return
        }
        val trimmed = committedText.trim()
        if (trimmed.isEmpty()) return
        val hanzi = Utf8Safety.extractHanziCodePoints(trimmed, limit = 8)
        if (hanzi.isEmpty() || hanzi.joinToString("") != trimmed) return

        val combinedChars = Utf8Safety.extractHanziCodePoints(curr.recordedPhraseBuffer + trimmed, limit = 8)
        val nextPhrase = combinedChars.joinToString("")
        val derivedCode = CodetableCodeDeriver.deriveXiaohe4Code(nextPhrase, reverseLookupMapProvider())
        host.stateFlow.update {
            it.copy(
                recordedPhraseBuffer = nextPhrase,
                recordedPhraseCode = derivedCode
            )
        }
    }

    fun acceptPhraseSuggestion() {
        val curr = host.stateFlow.value
        if (curr.isPhraseRecording) {
            val word = curr.recordedPhraseBuffer.trim()
            val code = curr.recordedPhraseCode?.trim().orEmpty()
            if (word.codePointCount(0, word.length) < 2 || code.isEmpty()) {
                host.showQuickActionToast("请继续打出至少 2 个汉字以自动生成 4 码")
                return
            }
            host.performKeyFeedback(strong = true)
            host.stateFlow.update {
                it.copy(
                    isPhraseRecording = false,
                    recordedPhraseBuffer = "",
                    recordedPhraseCode = null
                )
            }
            onSaveUserPhrase?.invoke(word, code)
            return
        }

        val l2Word = curr.l2PhraseSuggestionWord?.trim().orEmpty()
        val l2Code = curr.l2PhraseSuggestionCode?.trim().orEmpty()
        if (l2Word.isEmpty() || l2Code.isEmpty()) return
        host.performKeyFeedback(strong = true)
        host.stateFlow.update {
            it.copy(l2PhraseSuggestionWord = null, l2PhraseSuggestionCode = null)
        }
        onSaveUserPhrase?.invoke(l2Word, l2Code)
    }

    fun dismissPhraseSuggestion() {
        val curr = host.stateFlow.value
        host.performKeyFeedback(strong = false)
        if (curr.isPhraseRecording) {
            host.stateFlow.update {
                it.copy(
                    isPhraseRecording = false,
                    recordedPhraseBuffer = "",
                    recordedPhraseCode = null
                )
            }
            return
        }
        host.stateFlow.update {
            it.copy(l2PhraseSuggestionWord = null, l2PhraseSuggestionCode = null)
        }
    }

    fun toggleFlypyLanguageMode() {
        invalidateFlypy14ClearUndo()
        host.performKeyFeedback(strong = true)
        val wasChinese = host.stateFlow.value.isFlypyChineseMode
        if (wasChinese && isComposing) {
            val res = activeEngine.onKey(KeyInput.Enter)
            if (res is EngineResult.Commit && res.text.isNotEmpty()) {
                host.commitDirectText(
                    text = res.text,
                    recordUndo = true,
                    markManualEdit = true,
                    playFeedback = false
                )
            }
            activeEngine.clear()
        } else {
            resetComposing()
        }
        predictionCoordinator.onPanelSwitched()
        val nextChinese = !wasChinese
        val currentInputType = host.stateFlow.value.currentInputType
        val settings = safeSettings()
        val lang = AppStrings.resolveLang(settings.appLanguage)
        val scheme = settings.inputScheme
        englishSmartTyper.resetSession()
        // Flip UI state immediately on frame 0 before any IO persistence or Binder IPC
        host.stateFlow.update {
            it.copy(
                isFlypyChineseMode = nextChinese,
                flypyComposingCode = "",
                flypy14BrowseBaseCode = "",
                preeditDisplay = "",
                t9Syllables = emptyList(),
                lockedSyllables = emptyList(),
                activeSyllable = "",
                flypyCandidates = emptyList(),
                hasMoreCandidates = false,
                isOrqDateActive = false,
                orqDateOffsetDays = 0,
                isFlypyCandidateSheetExpanded = false,
                predictionCandidates = emptyList(),
                aiCompletionSuggestion = null,
                englishSuggestions = emptyList(),
                englishSuggestionReplaceLength = 0
            )
        }
        val toastText = if (nextChinese) {
            "${AppStrings.inputSchemeShortBadge(scheme, lang)} · ${AppStrings.inputSchemeLabel(scheme, lang)}"
        } else {
            AppStrings.pick(lang, "EN · 英文键盘", "EN · English Keyboard", "EN · 英文鍵盤")
        }
        host.showQuickActionToast(toastText)
        if (!ImeLogic.isPasswordEditorInputType(currentInputType)) {
            host.scope.launch(Dispatchers.IO) {
                runCatching {
                    host.repository.updateSettings {
                        it.copy(
                            lastKeyboardTab = KeyboardTabMode.QWERTY.name,
                            lastQwertyIsChinese = nextChinese
                        )
                    }
                }
            }
        }
        host.scope.launch(Dispatchers.Main.immediate) {
            refreshEnglishAutoCapState()
        }
    }

    fun commitQwertyChar(ch: String) {
        if (ch.isEmpty()) return
        invalidateFlypy14ClearUndo()
        predictionCoordinator.onUserKeyPressed()
        val curr = host.stateFlow.value
        if (curr.tabMode == KeyboardTabMode.QWERTY && curr.isFlypyChineseMode) {
            if (ch.length == 1) {
                host.performKeyFeedback(strong = false)
                val prevCode = activeEngine.state.value.rawCode
                lastCommitDuringDispatch = ""
                val result = activeEngine.onKey(KeyInput.CharKey(ch[0]))
                val committed = (result as? EngineResult.Commit)?.text?.ifEmpty { null }
                    ?: lastCommitDuringDispatch
                detectAndRecordSnippetHitIfMatched(prevCode, committed)
                handleEngineResult(result)
                return
            } else {
                val flushed = activeEngine.flush()
                syncEngineStateToUi()
                val combined = flushed + ch
                host.commitDirectText(
                    text = combined,
                    recordUndo = true,
                    markManualEdit = true
                )
                onCommittedTextForPhraseTracking(combined)
                predictionCoordinator.onWordCommitted(
                    committedText = combined,
                    isComposing = false
                )
                refreshPassiveMathSuggestion()
                return
            }
        }
        val triggersEmailDomains = ch.trimEnd().endsWith("@")
        if (!triggersEmailDomains) {
            if (PredictionStore.isPunctuationOrSymbolOnly(ch)) {
                predictionCoordinator.onPunctuationCommitted()
            } else {
                predictionCoordinator.dismissPredictions(resetChain = true)
            }
        }
        englishSmartTyper.onRegularInputCommitted()
        host.commitDirectText(text = ch, recordUndo = true, markManualEdit = true)
        if (triggersEmailDomains) {
            predictionCoordinator.onWordCommitted(
                committedText = ch,
                isComposing = false
            )
        }
        refreshEnglishWordSuggestions()
        refreshPassiveMathSuggestion()
        refreshEnglishAutoCapState()
    }

    fun handleCommaOrPeriodKey(isComma: Boolean) {
        invalidateFlypy14ClearUndo()
        predictionCoordinator.onUserKeyPressed()
        val curr = host.stateFlow.value
        if (curr.tabMode == KeyboardTabMode.QWERTY && curr.isFlypyChineseMode) {
            host.performKeyFeedback(strong = false)
            val quickSelect = safeSettings().flypyCommaPeriodQuickSelect
            val prevCode = activeEngine.state.value.rawCode
            lastCommitDuringDispatch = ""
            val result = activeEngine.onKey(
                KeyInput.CommaOrPeriod(
                    isComma = isComma,
                    commaPeriodQuickSelect = quickSelect
                )
            )
            val committed = (result as? EngineResult.Commit)?.text?.ifEmpty { null }
                ?: lastCommitDuringDispatch
            detectAndRecordSnippetHitIfMatched(prevCode, committed)
            handleEngineResult(result)
            return
        }
        val punct = if (isComma) "," else "."
        predictionCoordinator.onPunctuationCommitted()
        if (tryCommitEnglishAutoCorrectDelimiter(punct)) {
            return
        }
        host.commitDirectText(
            text = punct,
            recordUndo = true,
            markManualEdit = true
        )
        refreshEnglishWordSuggestions()
        refreshEnglishAutoCapState()
    }

    fun selectFlypyCandidate(index: Int) {
        invalidateFlypy14ClearUndo()
        predictionCoordinator.onUserKeyPressed()
        host.performKeyFeedback(strong = false)
        val prevCode = activeEngine.state.value.rawCode
        lastCommitDuringDispatch = ""
        val result = activeEngine.select(index)
        val committed = (result as? EngineResult.Commit)?.text?.ifEmpty { null }
            ?: lastCommitDuringDispatch
        detectAndRecordSnippetHitIfMatched(prevCode, committed)
        handleEngineResult(result)
    }

    fun pickFlypy14Candidate(index: Int, text: String, snapshot: ImeUiState): Boolean {
        return pickCandidateWithSnapshot(index = index, text = text, snapshot = snapshot)
    }

    /**
     * All-scheme snapshot-verified candidate selection (ADR-009): validates session token, active
     * scheme, input revision, composing code, syllable state, and candidate text at [index] across
     * 14-key, 26-key, Full Pinyin, and T9 before committing.
     */
    fun pickCandidateWithSnapshot(index: Int, text: String, snapshot: ImeUiState): Boolean {
        if (index < 0 || text.isEmpty()) return false
        val curr = host.stateFlow.value
        if (snapshot.inputSessionToken != curr.inputSessionToken) return false
        if (snapshot.activeInputScheme != curr.activeInputScheme) return false
        if (!curr.isFlypyChineseMode || curr.tabMode != KeyboardTabMode.QWERTY) return false

        val engine = activeRimeDelegate()
        val v2Engine = activeV2Delegate()
        if (engine != null) {
            if (engine.inputScheme != curr.activeInputScheme) return false
            val engineState = engine.state.value
            if (!engine.isComposing || !engineState.isComposing) return false

            val currentRevision = engine.flypy14InputRevision
            if (snapshot.flypy14InputRevision != currentRevision ||
                curr.flypy14InputRevision != currentRevision
            ) {
                return false
            }

            val currentRawCode = engineState.rawCode
            if (currentRawCode.isEmpty() ||
                snapshot.flypyComposingCode != currentRawCode ||
                curr.flypyComposingCode != currentRawCode
            ) {
                return false
            }

            val currentActiveSyllable = engine.syllableBrowse?.selected ?: engineState.activeSyllable
            val currentLockedSyllables = engine.syllableBrowse?.locked ?: engineState.lockedSyllables
            if (snapshot.activeSyllable != currentActiveSyllable ||
                curr.activeSyllable != currentActiveSyllable ||
                snapshot.lockedSyllables != currentLockedSyllables ||
                curr.lockedSyllables != currentLockedSyllables
            ) {
                return false
            }

            if (snapshot.flypyCandidates.getOrNull(index)?.text != text) return false
            if (curr.flypyCandidates.getOrNull(index)?.text != text) return false
            if (engineState.candidates.getOrNull(index)?.text != text) return false
        } else if (v2Engine != null) {
            val engineState = v2Engine.state.value
            if (!engineState.isComposing) return false
            val currentRevision = v2Engine.flypy14InputRevision
            if (snapshot.flypy14InputRevision != currentRevision ||
                curr.flypy14InputRevision != currentRevision
            ) {
                return false
            }
            if (engineState.rawCode.isEmpty() ||
                snapshot.flypyComposingCode != engineState.rawCode ||
                curr.flypyComposingCode != engineState.rawCode
            ) {
                return false
            }
            if (snapshot.activeSyllable != engineState.activeSyllable ||
                curr.activeSyllable != engineState.activeSyllable ||
                snapshot.lockedSyllables != engineState.lockedSyllables ||
                curr.lockedSyllables != engineState.lockedSyllables
            ) {
                return false
            }
            if (snapshot.flypyCandidates.getOrNull(index)?.text != text) return false
            if (curr.flypyCandidates.getOrNull(index)?.text != text) return false
            if (engineState.candidates.getOrNull(index)?.text != text) return false
        } else {
            val engineState = activeEngine.state.value
            if (!engineState.isComposing) return false
            if (snapshot.flypyComposingCode != engineState.rawCode ||
                curr.flypyComposingCode != engineState.rawCode
            ) {
                return false
            }
            if (snapshot.flypyCandidates.getOrNull(index)?.text != text) return false
            if (curr.flypyCandidates.getOrNull(index)?.text != text) return false
            if (engineState.candidates.getOrNull(index)?.text != text) return false
        }

        selectFlypyCandidate(index)
        return true
    }

    private fun canBrowseFlypy14Collapsed(curr: ImeUiState, engine: RimeInputEngine): Boolean {
        return Flypy14Ux.BROWSE &&
            isFlypy14Active(curr, engine) &&
            curr.isFlypyComposing &&
            !curr.isClipboardOpen &&
            !curr.isEmojiOpen &&
            !curr.isToolPanelOpen &&
            !curr.isArcTranslateActive
    }

    fun browseSyllable(target: String?, pick: Boolean = false) {
        val v2 = activeV2Delegate()
        if (v2 != null) {
            invalidateFlypy14ClearUndo()
            predictionCoordinator.onUserKeyPressed()
            if (pick && !target.isNullOrEmpty()) {
                v2.pickFlypy14Reading(target)
            } else {
                v2.browseSyllable(target)
            }
            engineRouter?.syncStateFromActive()
            syncEngineStateToUi()
            host.performKeyFeedback(strong = false)
            return
        }
        val engine = activeRimeDelegate() ?: return
        val curr = host.stateFlow.value
        if (!curr.showCandidatePanel && !canBrowseFlypy14Collapsed(curr, engine)) return
        invalidateFlypy14ClearUndo()
        predictionCoordinator.onUserKeyPressed()
        // In 14-key mode, explicitly picking a concrete reading advances non-final segments while
        // keeping the final segment in temporary browse; swipe/accessibility browse and empty/null
        // targets stay on the original browse path.
        if (pick && isFlypy14Active(curr, engine) && !target.isNullOrEmpty()) {
            engine.pickFlypy14Reading(target)
        } else {
            engine.browseSyllable(target)
        }
        engineRouter?.syncStateFromActive()
        syncEngineStateToUi()
        host.performKeyFeedback(strong = false)
    }

    fun confirmFlypy14Browse(): Boolean {
        if (!Flypy14Ux.BROWSE) return false
        val curr = host.stateFlow.value
        val engine = activeRimeDelegate() ?: return false
        if (!isFlypy14Active(curr, engine)) return false
        val confirmed = engine.confirmFlypy14Browse()
        if (confirmed) {
            invalidateFlypy14ClearUndo()
            predictionCoordinator.onUserKeyPressed()
            host.performKeyFeedback(strong = false)
            engineRouter?.syncStateFromActive()
            syncEngineStateToUi()
        }
        return confirmed
    }

    fun selectT9Syllable(syllable: String) {
        if (syllable.isBlank()) return
        val v2 = activeV2Delegate()
        if (v2 != null) {
            invalidateFlypy14ClearUndo()
            predictionCoordinator.onUserKeyPressed()
            host.performKeyFeedback(strong = false)
            val result = v2.lockFlypy14Syllable(syllable)
            engineRouter?.syncStateFromActive()
            handleEngineResult(result)
            return
        }
        val rime = activeRimeDelegate() ?: return
        invalidateFlypy14ClearUndo()
        predictionCoordinator.onUserKeyPressed()
        host.performKeyFeedback(strong = false)
        val result = rime.lockT9Syllable(syllable)
        engineRouter?.syncStateFromActive()
        handleEngineResult(result)
    }

    fun unlockFlypy14Syllable(index: Int) {
        val v2 = activeV2Delegate()
        if (v2 != null) {
            invalidateFlypy14ClearUndo()
            predictionCoordinator.onUserKeyPressed()
            host.performKeyFeedback(strong = false)
            val result = v2.unlockFlypy14SyllableAt(index)
            engineRouter?.syncStateFromActive()
            handleEngineResult(result)
            return
        }
        val rime = activeRimeDelegate() ?: return
        invalidateFlypy14ClearUndo()
        predictionCoordinator.onUserKeyPressed()
        host.performKeyFeedback(strong = false)
        val result = rime.unlockFlypy14SyllableAt(index)
        engineRouter?.syncStateFromActive()
        handleEngineResult(result)
    }

    fun selectPredictionCandidate(index: Int) {
        selectPredictionCandidate(index = index, expectedText = null)
    }

    fun selectPredictionCandidate(index: Int, expectedText: String?): Boolean {
        val picked = host.stateFlow.value.predictionCandidates.getOrNull(index)?.text ?: return false
        if (expectedText != null && picked != expectedText) return false
        invalidateFlypy14ClearUndo()
        host.performKeyFeedback(strong = false)
        host.commitDirectText(
            text = picked,
            recordUndo = true,
            markManualEdit = true,
            playFeedback = false
        )
        recordPredictionHitIfEligible(savedKeys = picked.length.coerceAtLeast(1))
        predictionCoordinator.onWordCommitted(
            committedText = picked,
            isComposing = false
        )
        if (!host.stateFlow.value.isFlypyChineseMode) {
            host.stateFlow.update {
                it.copy(englishSuggestions = emptyList(), englishSuggestionReplaceLength = 0)
            }
            refreshEnglishAutoCapState()
        }
        return true
    }

    /**
     * Propagates swipe-up backspace undo (`performUndo`) as negative feedback into both
     * [SelectionHistory] (pick + 3-tier pairwise rollback/suppression) and [PredictionCoordinator]
     * (L2 bigram/trigram rollback/suppression).
     */
    fun onUndoRevertedCommittedText(undoneText: String, deletedChars: Int = undoneText.length) {
        val effectiveText = when {
            undoneText.isNotEmpty() -> undoneText
            deletedChars > 0 && lastCommittedForRepeat.length == deletedChars -> lastCommittedForRepeat
            else -> ""
        }
        val effectiveChars = deletedChars.coerceAtLeast(effectiveText.length)
        if (effectiveText.isNotEmpty()) {
            classicRimeEngineOrNull()?.selectionHistory?.deleted(effectiveText)
            nativeEngineV2?.onUndoDeletedText(effectiveText)
        }
        if (effectiveChars > 0) {
            predictionCoordinator.onBackspacePressed(deletedChars = effectiveChars)
        }
    }

    fun selectAiCompletion() {
        val suggestion = predictionCoordinator.selectAiCompletion() ?: return
        invalidateFlypy14ClearUndo()
        host.performKeyFeedback(strong = true)
        host.commitDirectText(
            text = suggestion,
            recordUndo = true,
            markManualEdit = true,
            playFeedback = false
        )
    }

    fun dismissPredictions() {
        host.performKeyFeedback(strong = false)
        predictionCoordinator.dismissPredictions(resetChain = false)
        host.stateFlow.update {
            it.copy(
                passiveMathResult = null,
                passiveMathExpression = null,
                passiveMathEndsWithEquals = false,
                englishSuggestions = emptyList(),
                englishSuggestionReplaceLength = 0,
                l2PhraseSuggestionWord = null,
                l2PhraseSuggestionCode = null,
                isPhraseRecording = false,
                recordedPhraseBuffer = "",
                recordedPhraseCode = null
            )
        }
    }

    fun onPanelSwitched() {
        invalidateFlypy14ClearUndo()
        predictionCoordinator.onPanelSwitched()
        host.stateFlow.update {
            it.copy(
                passiveMathResult = null,
                passiveMathExpression = null,
                passiveMathEndsWithEquals = false,
                englishSuggestions = emptyList(),
                englishSuggestionReplaceLength = 0
            )
        }
    }

    fun clearFlypyComposing() {
        host.performKeyFeedback(strong = false)
        val curr = host.stateFlow.value
        val engine = activeRimeDelegate()
        val shouldCaptureUndo = isComposing &&
            isFlypy14Active(curr, engine) &&
            !isSensitiveOrIncognito(curr)
        val capturedSnapshot = if (shouldCaptureUndo) {
            engine?.captureFlypy14Composition()
        } else {
            null
        }
        val sessionToken = curr.inputSessionToken
        val editorFieldId = host.currentEditorFieldId()
        val cleared = clearComposing()
        if (cleared && capturedSnapshot != null && engine != null) {
            armFlypy14ClearUndo(
                engine = engine,
                sessionToken = sessionToken,
                editorFieldId = editorFieldId,
                restore = { engine.restoreFlypy14Composition(capturedSnapshot) }
            )
        }
    }

    fun undoFlypy14Clear(): Boolean {
        val pending = pendingFlypy14ClearUndo ?: return false
        invalidateFlypy14ClearUndo()
        if (elapsedRealtimeProvider() >= pending.expiresAtElapsedRealtimeMs) return false
        val curr = host.stateFlow.value
        val engine = activeRimeDelegate() ?: return false
        if (engine !== pending.engine) return false
        if (pending.sessionToken != curr.inputSessionToken) return false
        if (pending.editorFieldId != host.currentEditorFieldId()) return false
        if (isSensitiveOrIncognito(curr)) return false
        if (!isFlypy14Active(curr, engine)) return false
        if (isComposing) return false

        val restored = pending.restore()
        if (!restored) return false
        host.performKeyFeedback(strong = false)
        syncEngineStateToUi()
        if (isComposing) {
            predictionCoordinator.onComposingStarted()
        }
        return true
    }

    fun flushFlypyComposing() {
        invalidateFlypy14ClearUndo()
        val flushed = activeEngine.flush()
        syncEngineStateToUi()
        if (flushed.isNotEmpty()) {
            host.commitDirectText(
                text = flushed,
                recordUndo = true,
                markManualEdit = true,
                playFeedback = false
            )
            predictionCoordinator.onWordCommitted(
                committedText = flushed,
                isComposing = false
            )
        } else {
            predictionCoordinator.dismissPredictions(resetChain = false)
        }
    }

    fun toggleFlypyCandidateSheet() {
        val curr = host.stateFlow.value
        val nextExpanded = !curr.isFlypyCandidateSheetExpanded
        val engine = activeRimeDelegate()
        val preserveBrowse = Flypy14Ux.BROWSE && isFlypy14Active(curr, engine)
        val hasExpandableContent = activeEngine.state.value.candidates.isNotEmpty() ||
            (preserveBrowse && (engine?.syllableBrowse != null || activeEngine.state.value.t9Syllables.isNotEmpty()))
        if (nextExpanded && (!isComposing || !hasExpandableContent)) return
        host.performKeyFeedback(strong = false)
        if (!preserveBrowse) {
            engine?.finishSyllableBrowse()
        }
        if (nextExpanded) {
            freezeActiveEngineCandidates()
            if (activeEngine.state.value.candidates.size < 60) activeEngine.requestMoreCandidates(60)
        }
        syncEngineStateToUi()
        host.stateFlow.update {
            it.copy(isFlypyCandidateSheetExpanded = nextExpanded)
        }
    }

    fun collapseFlypyCandidateSheet(): Boolean {
        val curr = host.stateFlow.value
        if (!curr.isFlypyCandidateSheetExpanded) return false
        val engine = activeRimeDelegate()
        val preserveBrowse = Flypy14Ux.BROWSE && isFlypy14Active(curr, engine)
        host.performKeyFeedback(strong = false)
        if (!preserveBrowse) {
            engine?.finishSyllableBrowse()
        }
        syncEngineStateToUi()
        host.stateFlow.update {
            if (it.isFlypyCandidateSheetExpanded) it.copy(isFlypyCandidateSheetExpanded = false) else it
        }
        return true
    }

    fun requestMoreCandidates(minCount: Int = 60) {
        activeEngine.requestMoreCandidates(minCount)
        syncEngineStateToUi()
    }

    fun insertSpace() {
        invalidateFlypy14ClearUndo()
        predictionCoordinator.onUserKeyPressed()
        val curr = host.stateFlow.value
        if (curr.tabMode == KeyboardTabMode.QWERTY && curr.isFlypyChineseMode && isComposing) {
            host.performKeyFeedback(strong = false)
            val prevCode = activeEngine.state.value.rawCode
            lastCommitDuringDispatch = ""
            val result = activeEngine.onKey(KeyInput.Space)
            val committed = (result as? EngineResult.Commit)?.text?.ifEmpty { null }
                ?: lastCommitDuringDispatch
            detectAndRecordSnippetHitIfMatched(prevCode, committed)
            handleEngineResult(result)
            return
        }
        if (
            curr.tabMode == KeyboardTabMode.QWERTY &&
            curr.isFlypyChineseMode &&
            !isComposing &&
            !curr.isToolPanelOpen &&
            !curr.isClipboardOpen &&
            curr.isPredictionBarVisible &&
            curr.predictionCandidates.isNotEmpty() &&
            !PredictionCoordinator.isEmailDomainSuggestion(curr.predictionCandidates.first().text)
        ) {
            selectPredictionCandidate(0)
            return
        }
        predictionCoordinator.dismissPredictions(resetChain = true)
        host.stateFlow.update {
            it.copy(
                passiveMathResult = null,
                passiveMathExpression = null,
                passiveMathEndsWithEquals = false,
                englishSuggestions = emptyList(),
                englishSuggestionReplaceLength = 0
            )
        }
        if (tryCommitEnglishAutoCorrectDelimiter(" ")) {
            return
        }
        host.tryAutoLearnFromRecentEdit()
        host.commitDirectText(" ", recordUndo = false, markManualEdit = false)
        refreshEnglishAutoCapState()
    }

    fun deleteBackward() {
        invalidateFlypy14ClearUndo()
        val curr = host.stateFlow.value
        if (curr.tabMode == KeyboardTabMode.QWERTY && curr.isFlypyChineseMode) {
            val result = activeEngine.onKey(KeyInput.Backspace())
            if (result != EngineResult.PassThrough) {
                predictionCoordinator.onBackspacePressed(deletedChars = 0)
                host.performKeyFeedback(strong = false)
                syncEngineStateToUi()
                return
            }
        }
        host.performKeyFeedback(strong = false)
        val ic = host.currentInputConnection()
        if (ic == null) {
            predictionCoordinator.onBackspacePressed(deletedChars = 1)
            return
        }
        var deletedChars = 1
        try {
            val selected = ic.getSelectedText(0)?.toString().orEmpty()
            if (selected.isNotEmpty()) {
                deletedChars = selected.length.coerceAtLeast(1)
                englishSmartTyper.resetSession()
                if (ic.commitText("", 1)) {
                    classicRimeEngineOrNull()?.selectionHistory?.deleted(selected)
                    nativeEngineV2?.onUndoDeletedText(selected)
                }
            } else {
                if (curr.tabMode == KeyboardTabMode.QWERTY && !curr.isFlypyChineseMode) {
                    val beforeForRevert = ic.getTextBeforeCursor(48, 0)?.toString().orEmpty()
                    val revert = englishSmartTyper.onBackspace(beforeForRevert)
                    if (revert != null) {
                        cancelSelectionHistoryUndo()
                        predictionCoordinator.onBackspacePressed(deletedChars = 0)
                        ic.beginBatchEdit()
                        ic.deleteSurroundingText(revert.deleteBeforeLength, 0)
                        ic.commitText(revert.restoredToken, 1)
                        ic.endBatchEdit()
                        host.recordManualEditTouch()
                        val restoredBefore = beforeForRevert
                            .dropLast(revert.deleteBeforeLength.coerceAtMost(beforeForRevert.length)) +
                            revert.restoredToken
                        refreshEnglishWordSuggestions()
                        refreshPassiveMathSuggestion()
                        refreshEnglishAutoCapState(overrideBeforeCursor = restoredBefore)
                        return
                    }
                } else {
                    englishSmartTyper.resetSession()
                }
                val before = ic.getTextBeforeCursor(2, 0)?.toString().orEmpty()
                val deleteLen = ImeLogic.computeBackspaceDeleteLength(before).coerceAtLeast(1)
                deletedChars = deleteLen
                if (ic.deleteSurroundingText(deleteLen, 0)) {
                    val deletedSlice = before.takeLast(deleteLen)
                    classicRimeEngineOrNull()?.selectionHistory?.deleted(deletedSlice)
                    nativeEngineV2?.onUndoDeletedText(deletedSlice)
                }
            }
            host.recordManualEditTouch()
        } catch (_: Exception) {
        }
        predictionCoordinator.onBackspacePressed(deletedChars = deletedChars)
        refreshEnglishWordSuggestions()
        refreshPassiveMathSuggestion()
        refreshEnglishAutoCapState()
    }

    fun performEnterOrNewline(onRunEqualEqualAskAi: (String, String) -> Unit) {
        invalidateFlypy14ClearUndo()
        predictionCoordinator.onUserKeyPressed()
        val curr = host.stateFlow.value
        if (curr.tabMode == KeyboardTabMode.QWERTY && curr.isFlypyChineseMode && isComposing) {
            val res = activeEngine.onKey(KeyInput.Enter)
            syncEngineStateToUi()
            when (res) {
                is EngineResult.Commit -> {
                    if (res.text.isNotEmpty()) {
                        predictionCoordinator.dismissPredictions(resetChain = true)
                        host.commitDirectText(
                            text = res.text,
                            recordUndo = true,
                            markManualEdit = true,
                            playFeedback = true
                        )
                    }
                    return
                }
                EngineResult.Consumed -> {
                    predictionCoordinator.dismissPredictions(resetChain = true)
                    host.performKeyFeedback(strong = false)
                    refreshPassiveMathSuggestion()
                    return
                }
                EngineResult.PassThrough -> Unit
            }
        }

        predictionCoordinator.dismissPredictions(resetChain = true)
        englishSmartTyper.resetSession()
        cancelSelectionHistoryUndo()

        host.performKeyFeedback(strong = false)
        host.tryAutoLearnFromRecentEdit()

        val ic = host.currentInputConnection() ?: return
        val actionInfo = ImeLogic.resolveEnterAction(
            imeOptions = host.stateFlow.value.currentImeOptions,
            inputType = host.stateFlow.value.currentInputType
        )
        val actionId = actionInfo.performEditorActionId
        if (actionId != null) {
            val handled = try {
                ic.performEditorAction(actionId)
            } catch (_: Exception) {
                false
            }
            if (!handled) {
                ic.commitText("\n", 1)
            }
        } else {
            ic.commitText("\n", 1)
        }
        refreshEnglishAutoCapState()
    }

    fun handleEditorShortcutAction(action: EditorShortcutAction) {
        resetComposing()
        host.performHaptic(strong = true)
        val ic = host.currentInputConnection() ?: return
        val lang = AppStrings.resolveLang(safeSettings().appLanguage)
        when (action) {
            EditorShortcutAction.SELECT_ALL -> {
                runCatching { ic.performContextMenuAction(android.R.id.selectAll) }
                host.showQuickActionToast(AppStrings.pick(lang, "✓ 已全选", "✓ Selected All", "✓ 已全選"))
            }
            EditorShortcutAction.CUT -> {
                cancelSelectionHistoryUndo()
                runCatching { ic.performContextMenuAction(android.R.id.cut) }
                host.recordManualEditTouch()
                host.syncSystemClipboardIfNeeded(allowFreshBanner = true)
                host.showQuickActionToast(AppStrings.pick(lang, "✓ 已剪切", "✓ Cut", "✓ 已剪下"))
            }
            EditorShortcutAction.COPY -> {
                runCatching { ic.performContextMenuAction(android.R.id.copy) }
                host.syncSystemClipboardIfNeeded(allowFreshBanner = true)
                host.showQuickActionToast(AppStrings.pick(lang, "✓ 已复制", "✓ Copied", "✓ 已複製"))
            }
            EditorShortcutAction.PASTE -> {
                cancelSelectionHistoryUndo()
                val handled = runCatching {
                    ic.performContextMenuAction(android.R.id.paste)
                }.getOrDefault(false)
                if (!handled) {
                    val clipText = host.readSystemClipboardText()
                    if (clipText.isNotEmpty()) {
                        host.commitDirectText(
                            text = clipText,
                            recordUndo = true,
                            markManualEdit = true,
                            playFeedback = false
                        )
                    }
                } else {
                    host.recordManualEditTouch()
                }
                host.showQuickActionToast(AppStrings.pick(lang, "✓ 已粘贴", "✓ Pasted", "✓ 已貼上"))
            }
        }
        refreshEnglishAutoCapState()
    }

    fun commitSecondarySymbol(symbol: String) {
        if (symbol.isEmpty()) return
        invalidateFlypy14ClearUndo()
        val state = host.stateFlow.value

        if (isComposing) {
            flushFlypyComposing()
        }
        val triggersEmailDomains = symbol.trimEnd().endsWith("@")
        if (!triggersEmailDomains) {
            predictionCoordinator.onPunctuationCommitted()
        }
        if (
            state.tabMode == KeyboardTabMode.QWERTY &&
            !state.isFlypyChineseMode &&
            symbol in setOf(".", ",", "!", "?", ";", ":")
        ) {
            if (tryCommitEnglishAutoCorrectDelimiter(symbol)) {
                return
            }
        } else {
            englishSmartTyper.onRegularInputCommitted()
        }
        host.commitDirectText(
            text = symbol,
            recordUndo = true,
            markManualEdit = true,
            playFeedback = true
        )
        if (triggersEmailDomains) {
            predictionCoordinator.onWordCommitted(
                committedText = symbol,
                isComposing = false
            )
        }
        refreshEnglishWordSuggestions()
        refreshPassiveMathSuggestion()
        refreshEnglishAutoCapState()
    }

    fun commitPairedSymbol(open: String, close: String) {
        invalidateFlypy14ClearUndo()
        if (isComposing) {
            flushFlypyComposing()
        }
        cancelSelectionHistoryUndo()
        predictionCoordinator.onPunctuationCommitted()
        host.performKeyFeedback(strong = false)
        val ic = host.currentInputConnection() ?: return
        val selected = host.readSelectedTextSafely()
        ic.beginBatchEdit()
        if (selected.isNotEmpty()) {
            ic.commitText("$open$selected$close", 1)
        } else {
            ic.commitText("$open$close", 1)
            val extracted = try {
                ic.getExtractedText(ExtractedTextRequest(), 0)
            } catch (_: Exception) {
                null
            }
            if (extracted != null && extracted.selectionStart >= close.length) {
                val cursorInside = extracted.selectionStart - close.length
                ic.setSelection(cursorInside, cursorInside)
            } else {
                val before = runCatching { ic.getTextBeforeCursor(4000, 0) }.getOrNull()
                if (before != null && before.length >= close.length) {
                    val cursorInside = before.length - close.length
                    ic.setSelection(cursorInside, cursorInside)
                } else {
                    repeat(close.length) {
                        runCatching {
                            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
                            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT))
                        }
                    }
                }
            }
        }
        ic.endBatchEdit()
        host.recordManualEditTouch()
    }

    fun insertPairedSymbol(left: String, right: String) {
        commitPairedSymbol(left, right)
    }

    fun moveCursorByChars(delta: Int) {
        if (delta == 0) return
        invalidateFlypy14ClearUndo()
        val curr = host.stateFlow.value
        val rimeEngine = activeRimeDelegate()
        val preserveFlypy14Composing = isComposing &&
            curr.tabMode == KeyboardTabMode.QWERTY &&
            curr.isFlypyChineseMode &&
            curr.activeInputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 &&
            (rimeEngine == null || rimeEngine.inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)
        if (isComposing && !preserveFlypy14Composing) {
            flushFlypyComposing()
        }
        cancelSelectionHistoryUndo()
        host.performHaptic(strong = false)
        val ic = host.currentInputConnection() ?: return
        val extracted = runCatching {
            ic.getExtractedText(ExtractedTextRequest(), 0)
        }.getOrNull()
        val fullText = extracted?.text
        if (extracted != null && fullText != null) {
            val baseCursor = extracted.selectionEnd.coerceIn(0, fullText.length)
            val target = (baseCursor + delta).coerceIn(0, fullText.length)
            if (target != baseCursor || extracted.selectionStart != extracted.selectionEnd) {
                runCatching { ic.setSelection(target, target) }
            }
            return
        }
        val keyCode = if (delta < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        val steps = abs(delta).coerceIn(1, 32)
        repeat(steps) {
            runCatching {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            }
        }
    }

    companion object {
        const val FLYPY14_CLEAR_UNDO_TIMEOUT_MS: Long = 3_000L
    }
}

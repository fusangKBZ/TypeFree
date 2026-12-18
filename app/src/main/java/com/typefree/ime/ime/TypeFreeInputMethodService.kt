package com.typefree.ime.ime

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.typefree.ime.TypeFreeApp
import com.typefree.ime.audio.WavAudioRecorder
import com.typefree.ime.bubble.CapturedChatContext
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.EngineCoreMode
import com.typefree.ime.data.HistoryRetention
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.KeyboardHeightMode
import com.typefree.ime.data.ToneStyle
import com.typefree.ime.data.VoiceIntentMode
import com.typefree.ime.data.stats.SchemeStatsKeys
import com.typefree.core.ime.coordinator.DirectCommandType
import com.typefree.ime.commit.AndroidCommitExecutor
import com.typefree.ime.ime.engine.Flypy14Timing
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.ime.v2.L2ArbiterCoordinator
import com.typefree.imecore.TypeNeoV2Bridge
import com.typefree.rime.NeuralRerankerBridge
import com.typefree.ime.ime.clipboard.ClipboardFilterTab
import com.typefree.ime.network.AiPipelineEngine
import com.typefree.ime.ui.AppDestinations
import com.typefree.ime.ui.theme.TypeFreeTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class TypeFreeInputMethodService : ComposeInputMethodService(), ImeHostCallbacks {

    override val repository: AppRepository
        get() = TypeFreeApp.instance.repository

    override val aiEngine: AiPipelineEngine
        get() = TypeFreeApp.instance.aiEngine

    private lateinit var audioRecorder: WavAudioRecorder

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    override val scope: CoroutineScope
        get() = serviceScope

    private var autoLearnToastJob: Job? = null
    private var quickToastJob: Job? = null
    private var freshClipBannerJob: Job? = null
    private var protectedVoiceToast: android.widget.Toast? = null
    private val staticPredictorReloading = AtomicBoolean(false)
    private val staticPredictorReloadPending = AtomicBoolean(false)

    private var clipboardManager: ClipboardManager? = null
    private var lastObservedSystemClip: String? = null
    private var lastObservedSystemClipTimestamp: Long = 0L
    private val primaryClipListener = ClipboardManager.OnPrimaryClipChangedListener {
        syncSystemClipboardInternal(allowFreshBanner = true, fromSystemChangeEvent = true)
    }

    private val undoStack = ArrayDeque<UndoSnapshot>()
    private var androidCommitExecutor: AndroidCommitExecutor? = null
    private var currentEditorFieldId: Int = 0
    private var lastEditorTextSyncMs: Long = 0L
    private var consumedBackKeyDownForCandidateSheet: Boolean = false
    private var candidateSheetBackCallback: Any? = null
    private var candidateSheetBackRegistered: Boolean = false

    // Auto-Learned Dictionary (`Auto-added`) tracking state
    private var lastDictatedFullText: String? = null
    private var lastDictatedAtMs: Long = 0L
    private var hasManualEditSinceDictation: Boolean = false

    private val _imeState = MutableStateFlow(ImeUiState())
    override val stateFlow: MutableStateFlow<ImeUiState>
        get() = _imeState
    val imeState = _imeState.asStateFlow()

    val typingController = TypingController(host = this)
    val voiceController = VoiceController(
        host = this,
        audioRecorderProvider = { audioRecorder },
        onExternalCommitToEngine = { text -> typingController.recordExternalCommit(text) },
        onResetComposing = { typingController.resetComposing() },
        onFlushFlypy14Composing = { typingController.flushFlypyComposing() },
        flypy14ComposingSnapshotProvider = { typingController.captureFlypy14VoiceComposingState() },
        onShowProtectedVoiceHint = { message -> showProtectedVoiceSystemToast(message) }
    )

    private fun showProtectedVoiceSystemToast(message: String) {
        if (message.isBlank()) return
        serviceScope.launch(Dispatchers.Main.immediate) {
            runCatching {
                protectedVoiceToast?.cancel()
                protectedVoiceToast = android.widget.Toast
                    .makeText(applicationContext, message, android.widget.Toast.LENGTH_SHORT)
                    .also { it.show() }
            }
        }
    }

    private fun scheduleStaticPredictorReload(sharedDir: File) {
        if (!staticPredictorReloading.compareAndSet(false, true)) {
            staticPredictorReloadPending.set(true)
            return
        }
        serviceScope.launch(Dispatchers.IO) {
            try {
                do {
                    staticPredictorReloadPending.set(false)
                    runCatching {
                        typingController.staticPredictor.reloadFromRimeSharedDir(sharedDir)
                    }
                } while (staticPredictorReloadPending.get())
            } finally {
                staticPredictorReloading.set(false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioRecorder = WavAudioRecorder(this)
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        runCatching {
            clipboardManager?.addPrimaryClipChangedListener(primaryClipListener)
        }
        syncSystemClipboardIfNeeded(allowFreshBanner = false)
        val initialSettings = repository.settings.value
        val initialMode = ImeLogic.resolveInitialKeyboardMode(
            settings = initialSettings,
            isPasswordField = false
        )
        _imeState.update {
            it.copy(
                tabMode = initialMode.tabMode,
                isFlypyChineseMode = initialMode.isFlypyChineseMode,
                activeInputScheme = initialSettings.inputScheme,
                activeHeightLevel = initialSettings.keyboardHeightLevel,
                activeHeightMode = initialSettings.keyboardHeightMode,
                activeLiftLevel = initialSettings.keyboardLiftLevel
            )
        }
        typingController.l2ArbiterCoordinator = L2ArbiterCoordinator(
            client = TypeFreeApp.instance.localAiClient,
            enabledProvider = { repository.settings.value.v2L2ArbiterEnabled }
        )
        val nativeEngineV2 = typingController.createDefaultNativeEngineV2(
            initialScheme = initialSettings.inputScheme
        )
        val engineRouter = typingController.attachEngineRouter(
            classicEngine = TypeFreeApp.instance.rimeInputEngine,
            v2Engine = nativeEngineV2
        )
        TypeFreeApp.instance.rimeDataManager.skipRimeRebuildWhenV2Active = {
            engineRouter.isV2Active()
        }
        typingController.onUndoRequested = { performUndo() }
        typingController.isRimeReady = TypeFreeApp.instance.rimeDataManager.isReady
        TypeFreeApp.instance.ensureRimeDeployed()
        serviceScope.launch(Dispatchers.IO) {
            runCatching {
                typingController.staticPredictor.loadFromContextIfAvailable(applicationContext)
            }
            runCatching {
                typingController.symSpellEnglishEngine.loadFromContextAssets(applicationContext)
            }
            runCatching {
                initializeNativeEngineV2Async(nativeEngineV2, engineRouter)
            }
        }
        serviceScope.launch {
            TypeFreeApp.instance.rimeDataManager.deploymentState.collect { deployState ->
                val ready = deployState is RimeDeploymentState.Ready
                typingController.isRimeReady = ready
                if (ready) {
                    val activeScheme = repository.settings.value.inputScheme
                    val dm = TypeFreeApp.instance.rimeDataManager
                    TypeFreeApp.instance.rimeInputEngine.setInputScheme(activeScheme)
                    typingController.setFixedCandidateOrder(repository.settings.value.fixedCandidateOrder)
                    typingController.setIncognitoMode(_imeState.value.isIncognitoMode)
                    scheduleStaticPredictorReload(dm.sharedDir)
                }
                _imeState.update { prev ->
                    prev.copy(
                        isRimeDeploying = if (engineRouter.isV2Active()) false else prev.activeInputScheme.usesRime && !ready,
                        codetableEnhancerActive = false,
                        singleCharModeEnabled = false,
                        pinnedWordsForCurrentCode = emptySet()
                    )
                }
                if (ready && typingController.isComposing) {
                    typingController.syncEngineStateToUi()
                }
            }
        }
        serviceScope.launch {
            var lastVersion = TypeFreeApp.instance.rimeDataManager.metadataVersion.value
            TypeFreeApp.instance.rimeDataManager.metadataVersion.collect { version ->
                if (version != lastVersion) {
                    lastVersion = version
                    val dm = TypeFreeApp.instance.rimeDataManager
                    scheduleStaticPredictorReload(dm.sharedDir)
                }
            }
        }
        serviceScope.launch {
            var lastFlypySetting: Boolean? = null
            var lastScheme: InputScheme? = null
            var lastEngineCoreMode: EngineCoreMode? = null
            var lastFixedOrder: Boolean? = null
            var lastIncognito: Boolean? = null
            var lastHeightLevel: Int? = null
            var lastHeightMode: com.typefree.ime.data.KeyboardHeightMode? = null
            var lastLiftLevel: Int? = null
            repository.settings.collect { currentSettings ->
                val isFirstEmission = lastScheme == null
                val schemeChanged = lastScheme != null && lastScheme != currentSettings.inputScheme
                val coreModeChanged = lastEngineCoreMode != null && lastEngineCoreMode != currentSettings.engineCoreMode
                if (isFirstEmission || schemeChanged || coreModeChanged) {
                    typingController.engineRouter?.syncModeAndScheme(currentSettings.inputScheme)
                        ?: TypeFreeApp.instance.rimeInputEngine.setInputScheme(currentSettings.inputScheme)
                    lastScheme = currentSettings.inputScheme
                    lastEngineCoreMode = currentSettings.engineCoreMode
                    if (schemeChanged || coreModeChanged) {
                        resetFlypy14SessionPrivacyAndTiming()
                        voiceController.cancelFlypy14VoiceIfActive()
                        typingController.resetComposing()
                    }
                }
                if (isFirstEmission || lastFixedOrder != currentSettings.fixedCandidateOrder) {
                    lastFixedOrder = currentSettings.fixedCandidateOrder
                    typingController.setFixedCandidateOrder(currentSettings.fixedCandidateOrder)
                }
                val nextIncognito = ImeLogic.isIncognitoImeOptions(
                    imeOptions = _imeState.value.currentImeOptions,
                    inputType = _imeState.value.currentInputType,
                    manualIncognitoMode = currentSettings.manualIncognitoMode
                )
                if (isFirstEmission || lastIncognito != nextIncognito) {
                    lastIncognito = nextIncognito
                    typingController.setIncognitoMode(nextIncognito)
                }
                val uiLayoutChanged = isFirstEmission ||
                    schemeChanged ||
                    lastHeightLevel != currentSettings.keyboardHeightLevel ||
                    lastHeightMode != currentSettings.keyboardHeightMode ||
                    lastLiftLevel != currentSettings.keyboardLiftLevel ||
                    _imeState.value.isIncognitoMode != nextIncognito
                if (uiLayoutChanged) {
                    lastHeightLevel = currentSettings.keyboardHeightLevel
                    lastHeightMode = currentSettings.keyboardHeightMode
                    lastLiftLevel = currentSettings.keyboardLiftLevel
                    _imeState.update {
                        it.copy(
                            activeInputScheme = currentSettings.inputScheme,
                            codetableEnhancerActive = false,
                            singleCharModeEnabled = false,
                            pinnedWordsForCurrentCode = emptySet(),
                            isRimeDeploying = if (typingController.engineRouter?.isV2Active() == true) false else currentSettings.inputScheme.usesRime && !typingController.isRimeReady,
                            activeHeightLevel = currentSettings.keyboardHeightLevel,
                            activeHeightMode = currentSettings.keyboardHeightMode,
                            activeLiftLevel = currentSettings.keyboardLiftLevel,
                            isIncognitoMode = nextIncognito
                        )
                    }
                }
                val prevSetting = lastFlypySetting
                lastFlypySetting = currentSettings.flypyEnabled
                if (prevSetting != null && prevSetting != currentSettings.flypyEnabled) {
                    typingController.resetComposing()
                    val isPwd = ImeLogic.isPasswordEditorInputType(_imeState.value.currentInputType)
                    val nextChinese = currentSettings.flypyEnabled && !isPwd
                    if (currentSettings.flypyEnabled) {
                        repository.updateSettings { s -> s.copy(lastQwertyIsChinese = true) }
                    }
                    _imeState.update {
                        it.copy(
                            isFlypyChineseMode = nextChinese,
                            flypyComposingCode = "",
                            preeditDisplay = "",
                            flypyCandidates = emptyList(),
                            isFlypyCandidateSheetExpanded = false
                        )
                    }
                }
            }
        }
    }

    private fun initializeNativeEngineV2Async(
        v2Engine: com.typefree.ime.ime.engine.v2.Flypy14NativeEngineV2,
        router: com.typefree.ime.ime.engine.v2.EngineRouter
    ) {
        val baseDir = File(filesDir, "typeneo_v2").apply { mkdirs() }
        val baseTdatFile = File(baseDir, "base_v2.tdat")
        val assetExtracted = runCatching {
            val assetHeader = runCatching {
                assets.open("predict/base_v2.tdat").use { input ->
                    val buf = ByteArray(64)
                    var off = 0
                    while (off < 64) {
                        val n = input.read(buf, off, 64 - off)
                        if (n <= 0) break
                        off += n
                    }
                    if (off == 64) buf else null
                }
            }.getOrNull()
            val needsCopy = com.typefree.ime.ime.engine.v2.Tdat2DeltaWriter.needsBaseAssetRefresh(
                baseTdatFile,
                assetHeader
            )
            if (needsCopy) {
                val tmp = File(baseDir, "base_v2.tdat.tmp")
                assets.open("predict/base_v2.tdat").use { input ->
                    tmp.outputStream().use { out -> input.copyTo(out) }
                }
                if (!tmp.renameTo(baseTdatFile)) {
                    tmp.copyTo(baseTdatFile, overwrite = true)
                    tmp.delete()
                }
            }
            baseTdatFile.isFile && baseTdatFile.length() > 0L
        }.getOrDefault(false)

        if (assetExtracted && TypeNeoV2Bridge.isNativeLoaded()) {
            val ok = TypeNeoV2Bridge.initBaseLexicon(baseTdatFile.absolutePath)
            v2Engine.isBaseLexiconReady = ok
            if (ok) {
                val dm = TypeFreeApp.instance.rimeDataManager
                runCatching { dm.mountAllEnabledV2DeltaShards() }
                runCatching { TypeFreeApp.instance.scheduleLiveHotwordsRefreshIfStale() }
                runCatching {
                    val legacyPicks = File(noBackupFilesDir, "candidate-picks.tsv")
                        .takeIf { it.isFile }
                        ?: File(filesDir, "candidate-picks.tsv")
                    typingController.userMemory.migrateLegacySelectionHistoryIfNeeded(legacyPicks)
                    typingController.userMemory.syncVoiceDictionary(repository.settings.value.dictionary)
                    v2Engine.hydrateUserMemoryToNative()
                }
                if (!TypeNeoV2Bridge.isNeuralLoaded() && dm.installedNeuralModelFile() != null) {
                    runCatching { dm.syncNeuralRerankerRuntime() }
                }
                router.refreshActiveMode()
                if (router.isV2Active()) {
                    _imeState.update { it.copy(isRimeDeploying = false) }
                }
            }
        }
    }

    private fun activeRimeEngine(): RimeInputEngine? {
        return typingController.classicRimeEngineOrNull()
            ?: runCatching { TypeFreeApp.instance.rimeInputEngine }.getOrNull()
    }

    private fun cancelSelectionUndoAndFreezeEngine() {
        val engine = activeRimeEngine()
        engine?.selectionHistory?.cancelUndo()
        typingController.freezeActiveEngineCandidates()
    }

    private fun resetFlypy14SessionPrivacyAndTiming() {
        Flypy14Timing.end()
        NeuralRerankerBridge.cancelPending(clearPrefix = true)
        TypeNeoV2Bridge.cancelPending(clearPrefixCache = true)
        typingController.nativeEngineV2?.refreshSessionContext(clearBefore = true)
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        resetFlypy14SessionPrivacyAndTiming()
        val nextFieldId = attribute?.fieldId ?: 0
        if (!restarting || nextFieldId != currentEditorFieldId) {
            voiceController.cancelFlypy14VoiceIfActive()
        }
        cancelSelectionUndoAndFreezeEngine()
        typingController.invalidateFlypy14ClearUndo()
        currentEditorFieldId = nextFieldId
        if (!restarting) {
            lastDictatedFullText = null
            lastDictatedAtMs = 0L
            hasManualEditSinceDictation = false
            typingController.resetComposing()
            undoStack.clear()
        }
        syncEditorMetadata(attribute, restarting)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        val nextFieldId = info?.fieldId ?: 0
        val nextPackage = info?.packageName.orEmpty()
        if (!restarting ||
            nextFieldId != currentEditorFieldId ||
            (nextPackage.isNotEmpty() && nextPackage != _imeState.value.targetPackage)
        ) {
            resetFlypy14SessionPrivacyAndTiming()
        }
        currentEditorFieldId = nextFieldId
        info?.packageName?.let { typingController.onAppContextChanged(it) }
        repository.setImeWindowVisible(true)
        val latestHeightLevel = repository.settings.value.keyboardHeightLevel
        val latestHeightMode = repository.settings.value.keyboardHeightMode
        val latestLiftLevel = repository.settings.value.keyboardLiftLevel
        if (!restarting) {
            voiceController.cancelFlypy14VoiceIfActive()
            typingController.resetComposing()
            _imeState.update {
                it.copy(
                    isClipboardOpen = false,
                    isToolPanelOpen = false,
                    isToolPanelHeightExpanded = false,
                    voiceSubPanel = VoiceSubPanel.NONE,
                    capturedChatContext = CapturedChatContext(),
                    ignoreChatContextForThisTurn = false,
                    showChatContextDisclosurePrompt = false,
                    isPunctuationStripOpen = false,
                    isStylePickerExpanded = false,
                    flypyComposingCode = "",
                    preeditDisplay = "",
                    flypyCandidates = emptyList(),
                    isOrqDateActive = false,
                    orqDateOffsetDays = 0,
                    passiveMathResult = null,
                    passiveMathExpression = null,
                    passiveMathEndsWithEquals = false,
                    l2PhraseSuggestionWord = null,
                    l2PhraseSuggestionCode = null,
                    englishSuggestions = emptyList(),
                    englishSuggestionReplaceLength = 0,
                    isFlypyCandidateSheetExpanded = false,
                    predictionCandidates = emptyList(),
                    aiCompletionSuggestion = null,
                    activeHeightLevel = latestHeightLevel,
                    activeHeightMode = latestHeightMode,
                    activeLiftLevel = latestLiftLevel
                )
            }
        } else {
            _imeState.update {
                it.copy(
                    activeHeightLevel = latestHeightLevel,
                    activeHeightMode = latestHeightMode,
                    activeLiftLevel = latestLiftLevel
                )
            }
        }
        syncEditorMetadata(info, restarting)
        syncSystemClipboardIfNeeded(allowFreshBanner = true)
        syncCurrentEditorText()
        typingController.onEditorFocusOrCursorSettled(clearSessionBefore = !restarting)
        voiceController.warmVoiceConnectionsInBackground()
    }

    override fun onWindowShown() {
        super.onWindowShown()
        repository.setImeWindowVisible(true)
        syncSystemClipboardIfNeeded(allowFreshBanner = true)
        voiceController.warmVoiceConnectionsInBackground()
    }

    override fun onFinishInput() {
        resetFlypy14SessionPrivacyAndTiming()
        voiceController.cancelFlypy14VoiceIfActive()
        typingController.invalidateFlypy14ClearUndo()
        super.onFinishInput()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        resetFlypy14SessionPrivacyAndTiming()
        voiceController.cancelFlypy14VoiceIfActive()
        cancelSelectionUndoAndFreezeEngine()
        typingController.invalidateFlypy14ClearUndo()
        consumedBackKeyDownForCandidateSheet = false
        syncCandidateSheetBackCallback(false)
        tryAutoLearnFromRecentEdit()
        repository.setImeWindowVisible(false)
        _imeState.update {
            it.copy(
                capturedChatContext = CapturedChatContext(),
                ignoreChatContextForThisTurn = false,
                showChatContextDisclosurePrompt = false,
                isEmojiOpen = false,
                canUndoFlypy14Clear = false
            )
        }
        super.onFinishInputView(finishingInput)
    }

    private fun hasInteractivePinyinOverhang(st: ImeUiState): Boolean {
        return st.tabMode == KeyboardTabMode.QWERTY &&
            st.isFlypyComposing &&
            st.activeInputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 &&
            (st.t9Syllables.size > 1 || st.lockedSyllables.isNotEmpty() || st.hasNextSyllable)
    }

    override fun onComputeInsets(outInsets: Insets?) {
        super.onComputeInsets(outInsets)
        if (outInsets == null) return
        val decorHeight = window?.window?.decorView?.height ?: 0
        val hasPinyinOverhang = hasInteractivePinyinOverhang(_imeState.value)
        val overhangDp = if (hasPinyinOverhang) {
            KeyboardMetrics.PINYIN_OVERHANG_DP
        } else {
            KeyboardMetrics.FLOATING_PREEDIT_OVERHANG_DP
        }
        val floatingOverhangPx = (overhangDp * resources.displayMetrics.density).toInt()
        if (floatingOverhangPx > 0 && decorHeight > floatingOverhangPx) {
            val adjustedTop = KeyboardMetrics.computeFloatingOverhangContentTopInset(
                baseContentTopInsets = outInsets.contentTopInsets,
                floatingOverhangPx = floatingOverhangPx,
                decorHeight = decorHeight
            )
            outInsets.contentTopInsets = adjustedTop
            outInsets.visibleTopInsets = adjustedTop
            outInsets.touchableInsets = if (hasPinyinOverhang || _imeState.value.showCandidatePanel) {
                Insets.TOUCHABLE_INSETS_FRAME
            } else {
                Insets.TOUCHABLE_INSETS_CONTENT
            }
            outInsets.touchableRegion.setEmpty()
        }
    }

    private fun requestRefreshImeInsets() {
        runCatching {
            window?.window?.decorView?.let { decor ->
                decor.requestLayout()
                decor.invalidate()
            }
        }
    }

    private fun syncEditorMetadata(info: EditorInfo?, restarting: Boolean) {
        currentEditorFieldId = info?.fieldId ?: 0
        val pkg = info?.packageName.orEmpty()
        val appName = repository.resolveAppName(pkg)
        val inputType = info?.inputType ?: 0
        val imeOptions = info?.imeOptions ?: 0
        val selected = readSelectedTextSafely()
        val hasMicPerm = ::audioRecorder.isInitialized && audioRecorder.hasRecordPermission()
        val hasCachedWav = hasRetryWavFile()
        val settingsSnapshot = repository.settings.value
        val isPasswordField = ImeLogic.isPasswordEditorInputType(inputType)
        val isAsciiPreferredField = ImeLogic.isAsciiPreferredEditor(inputType, imeOptions)
        val isIncognito = ImeLogic.isIncognitoImeOptions(
            imeOptions = imeOptions,
            inputType = inputType,
            manualIncognitoMode = settingsSnapshot.manualIncognitoMode
        )
        typingController.setIncognitoMode(isIncognito)

        var shouldEnsureFlypyDict = false
        _imeState.update { prev ->
            val sessionMode = ImeLogic.resolveSessionKeyboardMode(
                previousTabMode = prev.tabMode,
                previousFlypyChineseMode = prev.isFlypyChineseMode,
                settings = settingsSnapshot,
                isPasswordField = isAsciiPreferredField,
                restarting = restarting
            )
            val effectiveTab = if (sessionMode.tabMode == KeyboardTabMode.VOICE) {
                KeyboardTabMode.QWERTY
            } else {
                sessionMode.tabMode
            }
            if (effectiveTab == KeyboardTabMode.QWERTY && !typingController.isDictionaryLoaded) {
                shouldEnsureFlypyDict = true
            }
            val currentPhase = prev.voicePhase
            val clearedPhase = if (
                currentPhase is VoicePhase.Error &&
                currentPhase.needsMicPermission &&
                hasMicPerm
            ) {
                VoicePhase.Idle
            } else {
                currentPhase
            }
            val nextIgnore = if (!restarting || selected.isBlank()) {
                false
            } else {
                prev.ignoreSelectionForThisTurn
            }
            prev.copy(
                voicePhase = clearedPhase,
                tabMode = effectiveTab,
                inputSessionToken = if (!restarting) prev.inputSessionToken + 1 else prev.inputSessionToken,
                targetPackage = pkg,
                targetAppName = appName,
                currentInputType = inputType,
                currentImeOptions = imeOptions,
                isIncognitoMode = isIncognito,
                activeInputScheme = settingsSnapshot.inputScheme,
                rawSelectedText = selected,
                ignoreSelectionForThisTurn = nextIgnore,
                hasCachedAudioForRetry = hasCachedWav,
                isFlypyChineseMode = sessionMode.isFlypyChineseMode,
                flypyComposingCode = if (!restarting) "" else prev.flypyComposingCode,
                preeditDisplay = if (!restarting) "" else prev.preeditDisplay,
                flypyCandidates = if (!restarting) emptyList() else prev.flypyCandidates,
                isFlypyCandidateSheetExpanded = if (!restarting) false else prev.isFlypyCandidateSheetExpanded,
                undoSnapshot = if (!restarting) null else prev.undoSnapshot
            )
        }
        if (!restarting) {
            typingController.englishSmartTyper.resetSession()
        }
        typingController.refreshEnglishAutoCapState()
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(
            oldSelStart,
            oldSelEnd,
            newSelStart,
            newSelEnd,
            candidatesStart,
            candidatesEnd
        )
        val selected = if (newSelStart != newSelEnd && newSelStart >= 0 && newSelEnd >= 0) {
            readSelectedTextSafely()
        } else {
            ""
        }
        _imeState.update { prev ->
            prev.copy(
                rawSelectedText = selected,
                ignoreSelectionForThisTurn = if (selected.isBlank()) {
                    false
                } else {
                    prev.ignoreSelectionForThisTurn
                }
            )
        }
        val stateSnap = _imeState.value
        val isFlypyComposing = stateSnap.isFlypyComposing
        val isSystemComposing = candidatesStart >= 0 && candidatesEnd > candidatesStart
        val isComposingNow = isFlypyComposing || isSystemComposing
        val selectionActuallyChanged = oldSelStart != newSelStart || oldSelEnd != newSelEnd
        if (selectionActuallyChanged &&
            (isFlypyComposing || typingController.isComposing)
        ) {
            activeRimeEngine()?.onContextChanged()
        }
        if (!isComposingNow) {
            typingController.refreshEnglishAutoCapState()
            if (selectionActuallyChanged) {
                typingController.onEditorFocusOrCursorSettled(clearSessionBefore = false)
            }
        }
        androidCommitExecutor?.notifyExternalCursorChange(newSelStart, newSelEnd)
        val looksClearedByHostSend = newSelStart == 0 &&
            newSelEnd == 0 &&
            candidatesStart == -1 &&
            candidatesEnd == -1
        val nowMs = System.currentTimeMillis()
        val shouldSyncEditorText = when {
            isComposingNow -> false
            looksClearedByHostSend -> true
            else -> (nowMs - lastEditorTextSyncMs) >= 180L
        }
        if (shouldSyncEditorText) {
            syncCurrentEditorText()
        }
        voiceController.onSelectionUpdated(
            oldSelStart = oldSelStart,
            oldSelEnd = oldSelEnd,
            newSelStart = newSelStart,
            newSelEnd = newSelEnd,
            candidatesStart = candidatesStart,
            candidatesEnd = candidatesEnd
        )
    }

    override fun onWindowHidden() {
        resetFlypy14SessionPrivacyAndTiming()
        consumedBackKeyDownForCandidateSheet = false
        syncCandidateSheetBackCallback(false)
        tryAutoLearnFromRecentEdit()
        repository.dailyStatsStore.flushAsync()
        repository.setImeWindowVisible(false)
        super.onWindowHidden()
        voiceController.stopRecordingOnTabSwitchOrWindowHidden()
        typingController.resetComposing()
        val hiddenBaseMode = ImeLogic.resolveInitialKeyboardMode(
            settings = repository.settings.value,
            isPasswordField = false
        )
        _imeState.update { prev ->
            prev.copy(
                tabMode = hiddenBaseMode.tabMode,
                isFlypyChineseMode = hiddenBaseMode.isFlypyChineseMode,
                inputSessionToken = prev.inputSessionToken + 1,
                voicePhase = if (prev.voicePhase is VoicePhase.Recording) VoicePhase.Idle else prev.voicePhase,
                voiceSubPanel = VoiceSubPanel.NONE,
                capturedChatContext = CapturedChatContext(),
                ignoreChatContextForThisTurn = false,
                showChatContextDisclosurePrompt = false,
                isArcTranslateActive = false,
                arcStartedFromHandsFree = false,
                isArcCancelHovered = false,
                isStylePickerExpanded = false,
                isPunctuationStripOpen = false,
                isHistoryDrawerOpen = false,
                isClipboardOpen = false,
                isEmojiOpen = false,
                isToolPanelOpen = false,
                isToolPanelHeightExpanded = false,
                flypyComposingCode = "",
                preeditDisplay = "",
                flypyCandidates = emptyList(),
                isOrqDateActive = false,
                orqDateOffsetDays = 0,
                passiveMathResult = null,
                passiveMathExpression = null,
                passiveMathEndsWithEquals = false,
                isPhraseRecording = false,
                recordedPhraseBuffer = "",
                recordedPhraseCode = null,
                l2PhraseSuggestionWord = null,
                l2PhraseSuggestionCode = null,
                englishSuggestions = emptyList(),
                englishSuggestionReplaceLength = 0,
                isFlypyCandidateSheetExpanded = false,
                canUndoFlypy14Clear = false,
                predictionCandidates = emptyList(),
                aiCompletionSuggestion = null
            )
        }
    }

    internal fun handleSystemBackPress(): Boolean {
        if (!_imeState.value.showCandidatePanel) return false
        return typingController.collapseFlypyCandidateSheet()
    }

    private fun syncCandidateSheetBackCallback(active: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val dispatcher = window?.onBackInvokedDispatcher ?: return
        if (active) {
            if (candidateSheetBackRegistered) return
            val callback = (candidateSheetBackCallback as? OnBackInvokedCallback)
                ?: OnBackInvokedCallback {
                    if (handleSystemBackPress()) {
                        syncCandidateSheetBackCallback(false)
                    }
                }.also { candidateSheetBackCallback = it }
            runCatching {
                dispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                    callback
                )
                candidateSheetBackRegistered = true
            }
        } else {
            if (!candidateSheetBackRegistered) return
            val callback = candidateSheetBackCallback as? OnBackInvokedCallback ?: return
            runCatching {
                dispatcher.unregisterOnBackInvokedCallback(callback)
            }
            candidateSheetBackRegistered = false
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event.repeatCount == 0) {
            if (isInputViewShown && handleSystemBackPress()) {
                consumedBackKeyDownForCandidateSheet = true
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && consumedBackKeyDownForCandidateSheet) {
            consumedBackKeyDownForCandidateSheet = false
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onDestroy() {
        resetFlypy14SessionPrivacyAndTiming()
        consumedBackKeyDownForCandidateSheet = false
        syncCandidateSheetBackCallback(false)
        typingController.invalidateFlypy14ClearUndo()
        repository.dailyStatsStore.flushAsync()
        repository.setImeWindowVisible(false)
        voiceController.onDestroy()
        autoLearnToastJob?.cancel()
        quickToastJob?.cancel()
        freshClipBannerJob?.cancel()
        runCatching { protectedVoiceToast?.cancel() }
        protectedVoiceToast = null
        runCatching {
            clipboardManager?.removePrimaryClipChangedListener(primaryClipListener)
        }
        if (::audioRecorder.isInitialized) {
            serviceScope.launch {
                audioRecorder.cancelRecording()
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    @Composable
    override fun KeyboardContent() {
        val settings by repository.settings.collectAsState()
        val uiState by imeState.collectAsState()
        val configuration = LocalConfiguration.current
        val serviceLandscape by serviceLandscapeState.collectAsState()
        val hasPinyinOverhang = hasInteractivePinyinOverhang(uiState)
        val showCandidatePanel = uiState.showCandidatePanel
        LaunchedEffect(hasPinyinOverhang) {
            requestRefreshImeInsets()
        }
        LaunchedEffect(showCandidatePanel) {
            syncCandidateSheetBackCallback(showCandidatePanel)
        }
        LaunchedEffect(uiState.flypyComposingCode, uiState.flypyCandidates) {
            if (uiState.flypyComposingCode.isNotEmpty() && uiState.flypyCandidates.isNotEmpty()) {
                typingController.onUiFrameRendered(uiState.flypyComposingCode, uiState.flypyCandidates)
            }
        }

        val effectiveShowNumberRow = settings.qwertyShowNumberRow &&
            uiState.activeInputScheme != InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 &&
            uiState.activeInputScheme != InputScheme.RIME_T9_PINYIN

        val (activeStyle, isAutoMatched) = remember(
            settings,
            uiState.targetPackage,
            uiState.currentInputType
        ) {
            repository.resolveActiveStyle(uiState.targetPackage, uiState.currentInputType)
        }

        val baseDensity = LocalDensity.current
        val lockedImeDensity = remember(baseDensity.density) {
            Density(density = baseDensity.density, fontScale = 1.0f)
        }

        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val dm = resources.displayMetrics
            val shortSidePx = minOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1)
            val viewportWidthPx = with(baseDensity) { maxWidth.toPx() }
            val isLandscape = if (maxWidth > 0.dp) {
                val wideAspect = maxWidth >= 480.dp && viewportWidthPx >= shortSidePx * 1.30f
                wideAspect || (serviceLandscape && maxWidth >= 480.dp)
            } else {
                serviceLandscape || configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            }

            val keyboardMetrics = remember(
                uiState.activeHeightLevel,
                uiState.activeHeightMode,
                uiState.activeLiftLevel,
                effectiveShowNumberRow,
                isLandscape
            ) {
                KeyboardMetrics.fromLevel(
                    level = uiState.activeHeightLevel,
                    isLandscape = isLandscape,
                    heightMode = uiState.activeHeightMode,
                    liftLevel = uiState.activeLiftLevel,
                    showNumberRow = effectiveShowNumberRow
                )
            }

            TypeFreeTheme(
                themePreference = settings.themePreference,
                appLanguage = settings.appLanguage
            ) {
                CompositionLocalProvider(
                    LocalDensity provides lockedImeDensity,
                    LocalKeyboardMetrics provides keyboardMetrics
                ) {
                    val stableOnAction = remember { ::handleImeUiAction }
                    val stableAmplitudeProvider = remember { { audioRecorder.amplitudes.value.lastOrNull() ?: 0f } }
                    KeyboardScreen(
                        uiState = uiState,
                        settings = settings,
                        activeStyle = activeStyle,
                        isAutoMatched = isAutoMatched,
                        amplitudeProvider = stableAmplitudeProvider,
                        amplitudesFlow = audioRecorder.amplitudes,
                        elapsedMsFlow = audioRecorder.elapsedMs,
                        clipboardItemsFlow = repository.clipboardItems,
                        pinnedClipboardItemsFlow = repository.clipboardPinnedItems,
                        smartClipboardItemsFlow = repository.clipboardSmartItems,
                        onAction = stableOnAction
                    )
                }
            }
        }
    }

    private fun handleImeUiAction(action: ImeUiAction) {
        when (action) {
            is ImeUiAction.SelectTab -> selectTabMode(action.tab)
            ImeUiAction.ToggleToolPanel -> toggleToolPanel()
            ImeUiAction.ToggleToolPanelHeight -> toggleToolPanelHeight()
            ImeUiAction.OpenHelpMeWrite -> voiceController.openOrRestoreVoicePenPanel()
            ImeUiAction.CloseSubPanel -> voiceController.closeVoiceSubPanel()
            ImeUiAction.DismissSpeakToEdit -> voiceController.dismissSpeakToEditForTurn()
            ImeUiAction.OpenClipboard -> openClipboardPanel()
            ImeUiAction.CloseClipboard -> closeClipboardPanel()
            ImeUiAction.ToggleEmojiPanel -> toggleEmojiPanel()
            ImeUiAction.CloseEmojiPanel -> closeEmojiPanel()
            is ImeUiAction.CommitEmoji -> commitEmoji(action.emoji)
            ImeUiAction.ToggleStylePicker -> toggleStylePicker()
            ImeUiAction.OpenStylePickerFromToolPanel -> openStylePickerFromToolPanel()
            ImeUiAction.TogglePunctuationStrip -> voiceController.togglePunctuationStrip()
            is ImeUiAction.OpenHostApp -> openHostApp(action.tabIndex, action.subTabIndex)

            ImeUiAction.StartVoiceRecording -> voiceController.handleMicPressDown(VoiceIntentMode.DICTATE)
            ImeUiAction.StopVoiceRecording -> voiceController.handleMicPressUp()
            is ImeUiAction.MicPressDown -> voiceController.handleMicPressDown(action.mode)
            ImeUiAction.MicPressUp -> voiceController.handleMicPressUp()
            ImeUiAction.FinishHandsFree -> voiceController.finishHandsFreeRecording()
            ImeUiAction.CancelVoiceRecording -> voiceController.cancelRecordingOrProcessing()
            ImeUiAction.Flypy14VoiceDown -> voiceController.handleFlypy14VoiceDown()
            ImeUiAction.Flypy14VoiceUp -> voiceController.handleFlypy14VoiceUp()
            ImeUiAction.Flypy14VoiceCancel -> voiceController.handleFlypy14VoiceCancel()
            ImeUiAction.RetryLastAudio -> voiceController.retryLastAudio()
            ImeUiAction.DismissError -> voiceController.dismissErrorBanner()
            is ImeUiAction.EnterArcTranslate -> voiceController.enterArcTranslateMode(action.startedFromHandsFree)
            is ImeUiAction.UpdateArcTranslate ->
                voiceController.updateArcTranslateSelection(action.selectedLanguage, action.cancelHovered)
            ImeUiAction.ReleaseArcTranslate -> voiceController.releaseArcTranslate()
            is ImeUiAction.SelectTranslateLanguage -> voiceController.selectTranslateLanguage(action.language)

            is ImeUiAction.SelectQuickEditChip -> voiceController.runQuickEditChip(action.chip)
            is ImeUiAction.SelectHelpWritePreset -> voiceController.toggleHelpWritePreset(action.preset)
            is ImeUiAction.RunHelpWriteDraftTransform -> voiceController.runHelpWriteDraftTransform(action.preset)
            ImeUiAction.OpenAskAiCard -> voiceController.openAskAiCardPanel()
            ImeUiAction.ReturnFromAskAiToQwerty -> voiceController.returnFromAskAiToQwerty()
            ImeUiAction.RetryAskAiCard -> voiceController.retryAskAiCard()
            ImeUiAction.DismissAskAiAndClearEditor -> voiceController.dismissAskAiAndClearEditor()
            ImeUiAction.CopyAskAiAnswer -> voiceController.copyAskAiAnswer()
            ImeUiAction.CommitAskAiAnswerToEditor -> voiceController.commitAskAiAnswerToEditor()
            ImeUiAction.StartAskAiFollowUp -> voiceController.startAskAiFollowUp()
            is ImeUiAction.SendAskAiQuickFollowUp -> voiceController.sendAskAiQuickFollowUp(action.prompt)
            ImeUiAction.ResetAskAiConversation -> voiceController.resetAskAiConversation()
            ImeUiAction.DirectGenerateHelpWrite -> voiceController.runSelectedHelpWritePresetDirect()
            ImeUiAction.AcceptChatContextDisclosure -> voiceController.acceptChatContextDisclosure()
            ImeUiAction.DeclineChatContextDisclosure -> voiceController.declineChatContextDisclosure()
            ImeUiAction.ToggleIgnoreChatContext -> voiceController.toggleIgnoreChatContextForTurn()

            ImeUiAction.SelectAutoStyle -> selectAutoStyle()
            is ImeUiAction.SelectManualStyle -> selectManualStyle(action.style)
            ImeUiAction.ToggleWhisperMode -> voiceController.toggleWhisperMode()
            ImeUiAction.ToggleManualIncognito -> toggleManualIncognito()
            ImeUiAction.ToggleAiCompletion -> toggleAiCompletion()
            ImeUiAction.ToggleLiveWrite -> toggleLiveWrite()
            ImeUiAction.CycleInputScheme -> cycleInputScheme()
            is ImeUiAction.SelectKeyboardHeightLevel -> selectKeyboardHeightLevel(action.level)
            is ImeUiAction.SelectKeyboardHeightMode -> selectKeyboardHeightMode(action.mode)
            is ImeUiAction.SelectKeyboardLiftLevel -> selectKeyboardLiftLevel(action.liftLevel)

            ImeUiAction.TriggerUndo -> performUndo()
            ImeUiAction.ClearInputBox -> clearCurrentInputBox()
            is ImeUiAction.PinCandidate -> pinCandidateFromBar(action.word)
            is ImeUiAction.UnpinCandidate -> unpinCandidateFromBar(action.word)
            is ImeUiAction.BlockCandidate -> blockCandidateFromBar(action.word)
            ImeUiAction.ToggleSingleCharMode -> toggleSingleCharMode()
            is ImeUiAction.TriggerKeyGesture -> typingController.handleKeyGesture(action.binding)
            ImeUiAction.SwipeUpPeriodSlash -> typingController.triggerSwipeUpPeriodSlash()
            is ImeUiAction.StepOrqDate -> typingController.stepOrqDate(action.deltaDays)
            ImeUiAction.TogglePhraseRecording -> typingController.togglePhraseRecording()
            ImeUiAction.AcceptPhraseSuggestion -> typingController.acceptPhraseSuggestion()
            ImeUiAction.DismissPhraseSuggestion -> typingController.dismissPhraseSuggestion()
            is ImeUiAction.SelectPassiveMath -> typingController.selectPassiveMath(action.result)
            is ImeUiAction.SelectEnglishSuggestion -> typingController.selectEnglishSuggestion(action.word)
            is ImeUiAction.CommitText -> {
                commitDirectText(action.text, recordUndo = true, markManualEdit = true)
                if (action.text.trimEnd().endsWith("@")) {
                    typingController.predictionCoordinator.onWordCommitted(
                        committedText = action.text,
                        isComposing = false
                    )
                }
            }
            is ImeUiAction.CommitQwertyChar -> typingController.commitQwertyChar(action.char)
            is ImeUiAction.CommaOrPeriodKey -> typingController.handleCommaOrPeriodKey(action.isComma)
            ImeUiAction.ToggleFlypyLanguageMode -> typingController.toggleFlypyLanguageMode()
            is ImeUiAction.SelectFlypyCandidate -> typingController.selectFlypyCandidate(action.index)
            is ImeUiAction.PickFlypy14Candidate ->
                typingController.pickFlypy14Candidate(action.index, action.text, action.snapshot)
            is ImeUiAction.SelectT9Syllable -> typingController.selectT9Syllable(action.syllable)
            is ImeUiAction.UnlockFlypy14Syllable -> typingController.unlockFlypy14Syllable(action.index)
            ImeUiAction.ClearFlypyComposing -> typingController.clearFlypyComposing()
            ImeUiAction.UndoFlypy14Clear -> typingController.undoFlypy14Clear()
            ImeUiAction.FlushFlypyComposing -> typingController.flushFlypyComposing()
            ImeUiAction.ToggleFlypyCandidateSheet -> typingController.toggleFlypyCandidateSheet()
            is ImeUiAction.BrowseSyllable -> typingController.browseSyllable(action.target, action.pick)
            ImeUiAction.ConfirmFlypy14Browse -> typingController.confirmFlypy14Browse()
            ImeUiAction.FreezeCandidates -> {
                val stateSnap = _imeState.value
                if (stateSnap.activeInputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14 &&
                    stateSnap.isFlypyComposing
                ) {
                    Flypy14Timing.touch()
                }
                typingController.freezeActiveEngineCandidates()
                typingController.predictionCoordinator.freezePredictions()
            }
            ImeUiAction.RequestMoreCandidates -> typingController.requestMoreCandidates()
            is ImeUiAction.SelectPredictionCandidate -> selectPredictionCandidate(action.index)
            is ImeUiAction.SelectAiCompletion -> selectAiCompletion(action.text)
            ImeUiAction.DismissPredictions -> dismissPredictions()
            is ImeUiAction.RunEditorShortcut -> typingController.handleEditorShortcutAction(action.action)
            is ImeUiAction.InsertPairedSymbol -> typingController.commitPairedSymbol(action.left, action.right)
            is ImeUiAction.CommitSecondarySymbol -> typingController.commitSecondarySymbol(action.symbol)
            is ImeUiAction.MoveCursorByChars -> typingController.moveCursorByChars(action.delta)
            ImeUiAction.InsertSpace -> typingController.insertSpace()
            ImeUiAction.Backspace -> typingController.deleteBackward()
            ImeUiAction.EnterOrNewline -> performEnterOrNewline()
            ImeUiAction.HideKeyboard -> hideKeyboardSelf()
            ImeUiAction.SwitchKeyboard -> switchKeyboard()
            ImeUiAction.ShowImePicker -> showImePicker()

            is ImeUiAction.PasteClipboardText -> pasteFromClipboard(action.text)
            ImeUiAction.DismissFreshClipboardBanner -> dismissFreshClipboardBanner()
            is ImeUiAction.TogglePinClipboardItem -> togglePinClipboardEntry(action.id)
            is ImeUiAction.DeleteClipboardItem -> deleteClipboardEntry(action.id)
            ImeUiAction.ClearUnpinnedClipboard -> clearUnpinnedClipboardEntries()
            ImeUiAction.SaveSelectionToClipboard -> saveCurrentSelectionToClipboard()
            is ImeUiAction.CopyClipboardItemToPinned -> copyClipboardEntryToPinned(action.id)
            is ImeUiAction.DeleteClipboardItemInTab -> deleteClipboardEntryInTab(action.tab, action.id)
            is ImeUiAction.ClearClipboardTab -> clearClipboardEntriesInTab(action.tab)
            is ImeUiAction.SaveCurrentTextToClipboardTab -> saveCurrentTextToClipboardTab(action.tab)
            ImeUiAction.EnableClipboard -> enableClipboardFromKeyboard()
            ImeUiAction.OpenClipboardSettings -> openClipboardPreferencesInHostApp()
        }
    }

    // -------------------------------------------------------------------------
    // Mode Switching & Top-Level Navigation
    // -------------------------------------------------------------------------

    private fun selectTabMode(mode: KeyboardTabMode) {
        val targetMode = if (mode == KeyboardTabMode.VOICE) KeyboardTabMode.QWERTY else mode
        val prevMode = _imeState.value.tabMode
        if (prevMode == targetMode && !_imeState.value.isClipboardOpen && !_imeState.value.isToolPanelOpen) return

        performKeyFeedback(strong = false)

        if (prevMode == KeyboardTabMode.QWERTY && targetMode != KeyboardTabMode.QWERTY) {
            typingController.resetComposing()
            tryAutoLearnFromRecentEdit()
        } else {
            typingController.onPanelSwitched()
        }

        voiceController.stopRecordingOnTabSwitchOrWindowHidden()

        if (!ImeLogic.isPasswordEditorInputType(_imeState.value.currentInputType)) {
            repository.updateSettings { it.copy(lastKeyboardTab = targetMode.name) }
        }

        _imeState.update { prev ->
            prev.copy(
                tabMode = targetMode,
                voicePhase = if (prev.voicePhase is VoicePhase.Recording) VoicePhase.Idle else prev.voicePhase,
                voiceSubPanel = VoiceSubPanel.NONE,
                capturedChatContext = CapturedChatContext(),
                ignoreChatContextForThisTurn = false,
                showChatContextDisclosurePrompt = false,
                isArcTranslateActive = false,
                arcStartedFromHandsFree = false,
                isArcCancelHovered = false,
                isPunctuationStripOpen = false,
                isStylePickerExpanded = false,
                isClipboardOpen = false,
                isEmojiOpen = false,
                isToolPanelOpen = false,
                isToolPanelHeightExpanded = false,
                flypyComposingCode = "",
                preeditDisplay = "",
                flypyCandidates = emptyList(),
                isFlypyCandidateSheetExpanded = false
            )
        }
    }

    fun retryLastAudio() {
        voiceController.retryLastAudio()
    }

    fun performEnterOrNewline() {
        typingController.performEnterOrNewline(
            onRunEqualEqualAskAi = voiceController::runEqualEqualAskAi
        )
    }

    // -------------------------------------------------------------------------
    // Commit, Undo, Auto-Learned Dictionary (`Auto-added`), Style Selector
    // -------------------------------------------------------------------------

    override fun showQuickActionToast(message: String) {
        quickToastJob?.cancel()
        _imeState.update { it.copy(quickActionToast = message) }
        quickToastJob = serviceScope.launch {
            delay(1600L)
            _imeState.update { curr ->
                if (curr.quickActionToast == message) {
                    curr.copy(quickActionToast = null)
                } else {
                    curr
                }
            }
        }
    }

    override fun pushUndoSnapshot(snapshot: UndoSnapshot?) {
        if (snapshot == null) return
        undoStack.addFirst(snapshot)
        while (undoStack.size > 12) {
            undoStack.removeLast()
        }
    }

    override fun peekTopUndoSnapshot(): UndoSnapshot? = undoStack.firstOrNull()

    override fun commitDirectText(
        text: String,
        recordUndo: Boolean,
        markManualEdit: Boolean,
        playFeedback: Boolean
    ) {
        if (playFeedback) {
            performKeyFeedback(strong = false)
        }
        val ic = currentInputConnection ?: return
        val existingSelection = readSelectedTextSafely()
        ic.beginBatchEdit()
        ic.commitText(text, 1)
        ic.endBatchEdit()

        if (text.isNotEmpty()) {
            typingController.recordExternalCommit(text)
        }

        if (markManualEdit) {
            recordManualEditTouch()
            recordKeyboardCommitStatsIfEligible(text)
        }

        if (recordUndo) {
            val undo = ImeLogic.createUndoSnapshot(
                committedText = text,
                replacedSelection = existingSelection
            )
            pushUndoSnapshot(undo)
            _imeState.update {
                it.copy(
                    undoSnapshot = undoStack.firstOrNull(),
                    rawSelectedText = "",
                    ignoreSelectionForThisTurn = false
                )
            }
        }
        syncCurrentEditorText()
    }

    override fun currentEditorFieldId(): Int = currentEditorFieldId

    private fun recordKeyboardCommitStatsIfEligible(text: String) {
        if (text.isBlank()) return
        val stateSnap = _imeState.value
        val settingsSnap = repository.settings.value
        if (!settingsSnap.inputStatsEnabled ||
            settingsSnap.manualIncognitoMode ||
            stateSnap.isIncognitoMode ||
            ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType)
        ) {
            return
        }
        repository.dailyStatsStore.recordKeyboardCommit(
            charCount = text.length,
            schemeKey = SchemeStatsKeys.fromInputScheme(
                scheme = settingsSnap.inputScheme,
                isChineseMode = stateSnap.isFlypyChineseMode
            ),
            appName = stateSnap.targetAppName
        )
    }

    override fun onDictationCommittedForAutoLearn(fullBufferAfterCommit: String) {
        if (_imeState.value.isIncognitoMode) return
        lastDictatedFullText = fullBufferAfterCommit
        lastDictatedAtMs = System.currentTimeMillis()
        hasManualEditSinceDictation = false
    }

    override fun clearAutoLearnBaseline() {
        lastDictatedFullText = null
        hasManualEditSinceDictation = false
    }

    override fun recordManualEditTouch() {
        val baseline = lastDictatedFullText ?: return
        if (baseline.isBlank()) return
        if (System.currentTimeMillis() - lastDictatedAtMs <= ImeLogic.AUTO_LEARN_WINDOW_MS) {
            hasManualEditSinceDictation = true
        } else {
            lastDictatedFullText = null
            hasManualEditSinceDictation = false
        }
    }

    override fun tryAutoLearnFromRecentEdit() {
        if (_imeState.value.isIncognitoMode || !typingController.activeAllowsAutoLearn) {
            clearAutoLearnBaseline()
            return
        }
        val before = lastDictatedFullText ?: return
        val now = System.currentTimeMillis()
        if (now - lastDictatedAtMs > ImeLogic.AUTO_LEARN_WINDOW_MS) {
            lastDictatedFullText = null
            hasManualEditSinceDictation = false
            return
        }
        if (!hasManualEditSinceDictation) return

        val after = readFullEditorTextSafely()
        if (after.isBlank() || after == before) return

        val learnedEntry = repository.learnCorrectionFromDiff(
            beforeText = before,
            afterText = after
        )
        if (learnedEntry != null) {
            lastDictatedFullText = after
            hasManualEditSinceDictation = false
            showAutoLearnedToast(learnedEntry.term)
        }
    }

    private fun showAutoLearnedToast(term: String) {
        autoLearnToastJob?.cancel()
        _imeState.update {
            it.copy(autoLearnedToastTerm = term)
        }
        autoLearnToastJob = serviceScope.launch {
            delay(3200L)
            _imeState.update { curr ->
                if (curr.autoLearnedToastTerm == term) {
                    curr.copy(autoLearnedToastTerm = null)
                } else {
                    curr
                }
            }
        }
    }

    fun performUndo() {
        if (_imeState.value.isFlypyComposing && typingController.clearComposing()) {
            performKeyFeedback(strong = false)
            showQuickActionToast("已清码")
            return
        }

        val snapshot = undoStack.removeFirstOrNull() ?: _imeState.value.undoSnapshot ?: return
        val ic = currentInputConnection ?: return
        typingController.invalidateFlypy14ClearUndo()
        performKeyFeedback(strong = true)

        clearAutoLearnBaseline()

        val stateSnap = _imeState.value
        val isIncognito = stateSnap.isIncognitoMode ||
            typingController.isIncognitoMode ||
            repository.settings.value.manualIncognitoMode
        val currentlySelected = readSelectedTextSafely()
        val undoneText = if (snapshot.insertedTextLength > 0 && !isIncognito) {
            if (currentlySelected.isNotEmpty() && currentlySelected.length == snapshot.insertedTextLength) {
                currentlySelected
            } else {
                readSurroundingBeforeCursor(snapshot.insertedTextLength).takeLast(snapshot.insertedTextLength)
            }
        } else {
            ""
        }

        ic.beginBatchEdit()
        if (currentlySelected.isNotEmpty() && currentlySelected.length == snapshot.insertedTextLength) {
            ic.commitText(snapshot.replacedOriginalText, 1)
        } else {
            if (snapshot.insertedTextLength > 0) {
                ic.deleteSurroundingText(snapshot.insertedTextLength, 0)
            }
            if (snapshot.replacedOriginalText.isNotEmpty()) {
                ic.commitText(snapshot.replacedOriginalText, 1)
            }
        }
        ic.endBatchEdit()

        if (snapshot.insertedTextLength > 0) {
            typingController.onUndoRevertedCommittedText(
                undoneText = undoneText,
                deletedChars = snapshot.insertedTextLength
            )
        }

        _imeState.update {
            it.copy(
                undoSnapshot = undoStack.firstOrNull(),
                voicePhase = if (it.tabMode == KeyboardTabMode.VOICE) {
                    VoicePhase.SuccessToast(preview = "已撤销上次输入", latencyMs = 0L)
                } else {
                    it.voicePhase
                }
            )
        }
        if (_imeState.value.tabMode == KeyboardTabMode.VOICE) {
            voiceController.scheduleToastReset()
        } else {
            showQuickActionToast("↶ 已撤回上屏")
        }
    }

    fun clearCurrentInputBox() {
        if (_imeState.value.isFlypyComposing) {
            typingController.clearComposing()
        }
        val ic = currentInputConnection ?: return
        val extracted = runCatching {
            ic.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
        }.getOrNull()
        val extractedText = extracted?.text?.toString()
        val beforeText = if (extractedText == null) {
            runCatching { ic.getTextBeforeCursor(8000, 0)?.toString().orEmpty() }.getOrDefault("")
        } else {
            ""
        }
        val afterText = if (extractedText == null) {
            runCatching { ic.getTextAfterCursor(8000, 0)?.toString().orEmpty() }.getOrDefault("")
        } else {
            ""
        }
        val fullText = extractedText ?: (beforeText + afterText)
        if (fullText.isEmpty()) {
            performKeyFeedback(strong = false)
            showQuickActionToast("输入框已为空")
            return
        }

        performKeyFeedback(strong = true)
        clearAutoLearnBaseline()
        val snapshot = UndoSnapshot(
            insertedTextLength = 0,
            replacedOriginalText = fullText
        )
        undoStack.addFirst(snapshot)
        while (undoStack.size > 10) {
            undoStack.removeLast()
        }

        ic.beginBatchEdit()
        if (extractedText != null) {
            ic.setSelection(0, extractedText.length)
            ic.commitText("", 1)
        } else {
            ic.deleteSurroundingText(beforeText.length, afterText.length)
        }
        ic.endBatchEdit()

        _imeState.update { it.copy(undoSnapshot = undoStack.firstOrNull()) }
        showQuickActionToast("已清空输入框（可撤回）")
    }

    private fun toggleStylePicker() {
        performKeyFeedback(strong = false)
        _imeState.update {
            it.copy(
                isStylePickerExpanded = !it.isStylePickerExpanded,
                isPunctuationStripOpen = false,
                isHistoryDrawerOpen = false
            )
        }
    }

    private fun selectAutoStyle() {
        performKeyFeedback(strong = false)
        repository.updateSettings {
            it.copy(selectedManualStyleId = "auto", appAwareToneEnabled = true)
        }
        _imeState.update { it.copy(isStylePickerExpanded = false) }
    }

    private fun selectManualStyle(style: ToneStyle) {
        performKeyFeedback(strong = false)
        repository.updateSettings {
            it.copy(selectedManualStyleId = style.id)
        }
        _imeState.update { it.copy(isStylePickerExpanded = false) }
    }

    // -------------------------------------------------------------------------
    // Auxiliary Keyboard Actions (Hide, Switch IME, Select All, Open Host App)
    // -------------------------------------------------------------------------

    fun hideKeyboardSelf() {
        performKeyFeedback(strong = false)
        tryAutoLearnFromRecentEdit()
        try {
            requestHideSelf(0)
        } catch (_: Exception) {
        }
    }

    fun switchKeyboard() {
        performKeyFeedback(strong = false)
        tryAutoLearnFromRecentEdit()
        val switched = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                switchToPreviousInputMethod()
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
        if (!switched) {
            showImePicker()
        }
    }

    fun showImePicker() {
        performKeyFeedback(strong = false)
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showInputMethodPicker()
        } catch (_: Exception) {
        }
    }

    fun selectAllText() {
        performKeyFeedback(strong = false)
        try {
            currentInputConnection?.performContextMenuAction(android.R.id.selectAll)
        } catch (_: Exception) {
        }
    }

    fun insertSpace() {
        typingController.insertSpace()
    }

    fun deleteBackward() {
        typingController.deleteBackward()
    }

    fun openHostApp(tabIndex: Int = AppDestinations.TAB_HOME, subTabIndex: Int? = null) {
        performKeyFeedback(strong = false)
        tryAutoLearnFromRecentEdit()
        try {
            val intent = Intent().apply {
                setClassName(packageName, "com.typefree.ime.MainActivity")
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                putExtra(AppDestinations.EXTRA_OPEN_TAB, tabIndex)
                if (subTabIndex != null) {
                    putExtra(AppDestinations.EXTRA_SETTINGS_SUBTAB, subTabIndex)
                }
            }
            startActivity(intent)
            requestHideSelf(0)
        } catch (_: Exception) {
        }
    }

    // -------------------------------------------------------------------------
    // Built-in IME Clipboard Manager & Smart Quick-Paste Actions
    // -------------------------------------------------------------------------

    override fun syncSystemClipboardIfNeeded(allowFreshBanner: Boolean) {
        syncSystemClipboardInternal(allowFreshBanner = allowFreshBanner, fromSystemChangeEvent = false)
    }

    private fun syncSystemClipboardInternal(
        allowFreshBanner: Boolean,
        fromSystemChangeEvent: Boolean
    ) {
        if (_imeState.value.isIncognitoMode) return
        val currentSettings = repository.settings.value
        if (!currentSettings.clipboardEnabled) return

        val cm = clipboardManager
            ?: (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager).also {
                clipboardManager = it
            }
            ?: return

        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return
        if (clip.itemCount <= 0) return

        // Respect Android 13+ EXTRA_IS_SENSITIVE so password-manager secrets are not persisted
        val isSensitive = runCatching {
            clip.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) ?: false
        }.getOrDefault(false)
        if (isSensitive) return

        val rawText = runCatching {
            clip.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        }.getOrDefault("")
        val normalized = rawText.trim()
        val clipTimestampMs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { clip.description?.timestamp ?: 0L }.getOrDefault(0L)
        } else {
            0L
        }
        if (!AppRepository.shouldAcceptSystemClipboardSnapshot(
                normalizedText = normalized,
                clipTimestampMs = clipTimestampMs,
                lastObservedText = lastObservedSystemClip,
                lastObservedTimestampMs = lastObservedSystemClipTimestamp,
                fromSystemChangeEvent = fromSystemChangeEvent
            )
        ) {
            return
        }
        lastObservedSystemClip = normalized
        lastObservedSystemClipTimestamp = clipTimestampMs

        val savedEntry = repository.recordClipboardText(rawText) ?: return
        if (allowFreshBanner && currentSettings.clipboardQuickPasteSuggestion && !_imeState.value.isClipboardOpen) {
            freshClipBannerJob?.cancel()
            _imeState.update { it.copy(freshClipboardBannerItem = savedEntry) }
            freshClipBannerJob = serviceScope.launch {
                delay(45_000L)
                _imeState.update { curr ->
                    if (curr.freshClipboardBannerItem?.id == savedEntry.id) {
                        curr.copy(freshClipboardBannerItem = null)
                    } else {
                        curr
                    }
                }
            }
        }
    }

    private fun openClipboardPanel() {
        performKeyFeedback(strong = false)
        if (_imeState.value.isFlypyComposing) {
            typingController.resetComposing()
        } else {
            typingController.onPanelSwitched()
        }
        voiceController.stopRecordingOnTabSwitchOrWindowHidden()
        syncSystemClipboardIfNeeded(allowFreshBanner = false)
        freshClipBannerJob?.cancel()
        _imeState.update { prev ->
            prev.copy(
                isClipboardOpen = true,
                isEmojiOpen = false,
                isToolPanelOpen = false,
                isToolPanelHeightExpanded = false,
                freshClipboardBannerItem = null,
                voicePhase = if (prev.voicePhase is VoicePhase.Recording) VoicePhase.Idle else prev.voicePhase,
                isStylePickerExpanded = false,
                isPunctuationStripOpen = false
            )
        }
    }

    private fun closeClipboardPanel() {
        performKeyFeedback(strong = false)
        _imeState.update { it.copy(isClipboardOpen = false) }
    }

    private fun toggleEmojiPanel() {
        performKeyFeedback(strong = false)
        val willOpen = !_imeState.value.isEmojiOpen
        if (willOpen) {
            if (_imeState.value.isFlypyComposing) {
                typingController.resetComposing()
            } else {
                typingController.onPanelSwitched()
            }
            voiceController.stopRecordingOnTabSwitchOrWindowHidden()
        }
        _imeState.update { prev ->
            prev.copy(
                isEmojiOpen = willOpen,
                isClipboardOpen = false,
                isToolPanelOpen = false,
                isToolPanelHeightExpanded = false,
                voicePhase = if (willOpen && prev.voicePhase is VoicePhase.Recording) VoicePhase.Idle else prev.voicePhase,
                isStylePickerExpanded = false,
                isPunctuationStripOpen = false
            )
        }
    }

    private fun closeEmojiPanel() {
        performKeyFeedback(strong = false)
        _imeState.update { it.copy(isEmojiOpen = false) }
    }

    private fun commitEmoji(emoji: String) {
        if (emoji.isEmpty()) return
        commitDirectText(
            text = emoji,
            recordUndo = true,
            markManualEdit = true,
            playFeedback = true
        )
        _imeState.update { prev ->
            val nextRecent = (listOf(emoji) + prev.recentEmojis.filter { it != emoji }).take(24)
            prev.copy(recentEmojis = nextRecent)
        }
    }

    private fun dismissFreshClipboardBanner() {
        performKeyFeedback(strong = false)
        freshClipBannerJob?.cancel()
        _imeState.update { it.copy(freshClipboardBannerItem = null) }
    }

    private fun pasteFromClipboard(text: String) {
        if (text.isEmpty()) return
        if (_imeState.value.isFlypyComposing) {
            typingController.resetComposing()
        }
        freshClipBannerJob?.cancel()
        _imeState.update { it.copy(freshClipboardBannerItem = null) }
        commitDirectText(
            text = text,
            recordUndo = true,
            markManualEdit = true,
            playFeedback = true
        )
        showQuickActionToast("✓ 已粘贴")
    }

    private fun togglePinClipboardEntry(id: String) {
        performKeyFeedback(strong = false)
        repository.togglePinClipboardItem(id)
    }

    private fun deleteClipboardEntry(id: String) {
        performKeyFeedback(strong = false)
        repository.deleteClipboardItem(id)
        if (_imeState.value.freshClipboardBannerItem?.id == id) {
            freshClipBannerJob?.cancel()
            _imeState.update { it.copy(freshClipboardBannerItem = null) }
        }
    }

    private fun clearUnpinnedClipboardEntries() {
        performKeyFeedback(strong = true)
        repository.clearUnpinnedClipboardItems()
        _imeState.update { curr ->
            if (curr.freshClipboardBannerItem?.isPinned == true) {
                curr
            } else {
                curr.copy(freshClipboardBannerItem = null)
            }
        }
        showQuickActionToast("✓ 已清空未置顶记录")
    }

    private fun saveCurrentSelectionToClipboard() {
        val selected = readSelectedTextSafely().ifBlank { _imeState.value.rawSelectedText }
        if (selected.isBlank()) return
        performKeyFeedback(strong = true)
        repository.addPinnedClipboardPhrase(selected)
        showQuickActionToast("📌 已存入「常用」")
    }

    private fun copyClipboardEntryToPinned(id: String) {
        performKeyFeedback(strong = false)
        when (repository.toggleClipboardItemInPinned(id)) {
            true -> showQuickActionToast("📌 已存入「常用」")
            false -> showQuickActionToast("已取消常用")
            null -> Unit
        }
    }

    private fun deleteClipboardEntryInTab(tab: ClipboardFilterTab, id: String) {
        performKeyFeedback(strong = false)
        repository.deleteClipboardItemInTab(tab, id)
        if (tab == ClipboardFilterTab.ALL && _imeState.value.freshClipboardBannerItem?.id == id) {
            freshClipBannerJob?.cancel()
            _imeState.update { it.copy(freshClipboardBannerItem = null) }
        }
    }

    private fun clearClipboardEntriesInTab(tab: ClipboardFilterTab) {
        performKeyFeedback(strong = true)
        repository.clearClipboardTab(tab)
        if (tab == ClipboardFilterTab.ALL) {
            freshClipBannerJob?.cancel()
            _imeState.update { it.copy(freshClipboardBannerItem = null) }
        }
        val label = when (tab) {
            ClipboardFilterTab.ALL -> "全部"
            ClipboardFilterTab.PINNED -> "常用"
            ClipboardFilterTab.SMART -> "提取"
        }
        showQuickActionToast("✓ 已清空「$label」")
    }

    private fun saveCurrentTextToClipboardTab(tab: ClipboardFilterTab) {
        val candidate = readSelectedTextSafely().trim()
            .ifBlank { readFullEditorTextSafely().trim() }
            .ifBlank { _imeState.value.rawSelectedText.trim() }
            .ifBlank { _imeState.value.currentEditorText.trim() }
        if (candidate.isBlank()) return
        performKeyFeedback(strong = true)
        if (tab == ClipboardFilterTab.SMART) {
            repository.addSmartClipboardEntry(candidate)
            showQuickActionToast("✨ 已存入「提取」")
        } else {
            repository.addPinnedClipboardPhrase(candidate)
            showQuickActionToast("📌 已存入「常用」")
        }
    }

    private fun enableClipboardFromKeyboard() {
        performKeyFeedback(strong = false)
        repository.updateSettings { it.copy(clipboardEnabled = true) }
        lastObservedSystemClip = null
        lastObservedSystemClipTimestamp = 0L
        syncSystemClipboardIfNeeded(allowFreshBanner = false)
    }

    private fun openClipboardPreferencesInHostApp() {
        performKeyFeedback(strong = false)
        tryAutoLearnFromRecentEdit()
        try {
            val intent = Intent().apply {
                setClassName(packageName, "com.typefree.ime.MainActivity")
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                putExtra(AppDestinations.EXTRA_OPEN_TAB, AppDestinations.TAB_GENERAL)
                putExtra(AppDestinations.EXTRA_SETTINGS_SUBTAB, AppDestinations.SUBTAB_PREFERENCES)
            }
            startActivity(intent)
            requestHideSelf(0)
        } catch (_: Exception) {
        }
    }

    // -------------------------------------------------------------------------
    // Tool Panel (4x2 Grid) & Prediction / AI Completion Slot Actions
    // -------------------------------------------------------------------------

    private fun toggleToolPanel() {
        performKeyFeedback(strong = false)
        val willOpen = !_imeState.value.isToolPanelOpen
        if (willOpen) {
            if (_imeState.value.isFlypyComposing) {
                typingController.resetComposing()
            } else {
                typingController.onPanelSwitched()
            }
            voiceController.stopRecordingOnTabSwitchOrWindowHidden()
        }
        _imeState.update { prev ->
            prev.copy(
                isToolPanelOpen = willOpen,
                isToolPanelHeightExpanded = if (willOpen) prev.isToolPanelHeightExpanded else false,
                isClipboardOpen = false,
                isEmojiOpen = false,
                voicePhase = if (willOpen && prev.voicePhase is VoicePhase.Recording) VoicePhase.Idle else prev.voicePhase,
                isStylePickerExpanded = false,
                isPunctuationStripOpen = false
            )
        }
    }

    private fun toggleToolPanelHeight() {
        performKeyFeedback(strong = false)
        _imeState.update { it.copy(isToolPanelHeightExpanded = !it.isToolPanelHeightExpanded) }
    }

    private fun selectKeyboardHeightLevel(level: Int) {
        val clamped = level.coerceIn(KeyboardMetrics.MIN_LEVEL, KeyboardMetrics.MAX_LEVEL)
        performKeyFeedback(strong = false)
        repository.updateSettings { it.copy(keyboardHeightLevel = clamped) }
        _imeState.update { it.copy(activeHeightLevel = clamped) }
    }

    private fun selectKeyboardHeightMode(mode: KeyboardHeightMode) {
        performKeyFeedback(strong = false)
        repository.updateSettings { it.copy(keyboardHeightMode = mode) }
        _imeState.update { it.copy(activeHeightMode = mode) }
    }

    private fun selectKeyboardLiftLevel(liftLevel: Int) {
        val clamped = liftLevel.coerceIn(KeyboardMetrics.MIN_LIFT_LEVEL, KeyboardMetrics.MAX_LIFT_LEVEL)
        performKeyFeedback(strong = false)
        repository.updateSettings { it.copy(keyboardLiftLevel = clamped) }
        _imeState.update { it.copy(activeLiftLevel = clamped) }
    }

    private fun cycleInputScheme() {
        performKeyFeedback(strong = false)
        val current = repository.settings.value.inputScheme
        val hasCustom = TypeFreeApp.instance.rimeDataManager.hasCustomSchemaImported()
        val next = nextCycledInputScheme(current, hasCustomSchema = hasCustom)
        resetFlypy14SessionPrivacyAndTiming()
        voiceController.cancelFlypy14VoiceIfActive()
        typingController.resetComposing()
        repository.updateSettings { it.copy(inputScheme = next) }
        _imeState.update { it.copy(activeInputScheme = next) }
        showQuickActionToast("输入方案：${next.label}")
    }

    private fun toggleManualIncognito() {
        performKeyFeedback(strong = true)
        val nextManual = !repository.settings.value.manualIncognitoMode
        repository.updateSettings { it.copy(manualIncognitoMode = nextManual) }
        val curr = _imeState.value
        val effectiveIncognito = ImeLogic.isIncognitoImeOptions(
            imeOptions = curr.currentImeOptions,
            inputType = curr.currentInputType,
            manualIncognitoMode = nextManual
        )
        typingController.setIncognitoMode(effectiveIncognito)
        if (effectiveIncognito) {
            typingController.nativeEngineV2?.refreshSessionContext(clearBefore = true)
        }
        _imeState.update {
            it.copy(
                isIncognitoMode = effectiveIncognito,
                currentEditorText = if (effectiveIncognito) "" else it.currentEditorText,
                capturedChatContext = if (effectiveIncognito) CapturedChatContext() else it.capturedChatContext,
                aiCompletionSuggestion = if (effectiveIncognito) null else it.aiCompletionSuggestion
            )
        }
        showQuickActionToast(
            if (nextManual) "🕵️ 已开启手动无痕模式（暂停历史、词频与读屏）" else "✓ 已关闭手动无痕模式"
        )
    }

    private fun openStylePickerFromToolPanel() {
        performKeyFeedback(strong = false)
        _imeState.update {
            it.copy(
                isToolPanelOpen = false,
                isToolPanelHeightExpanded = false,
                isStylePickerExpanded = true,
                isPunctuationStripOpen = false,
                isHistoryDrawerOpen = false
            )
        }
    }

    private fun toggleAiCompletion() {
        performKeyFeedback(strong = false)
        val next = !repository.settings.value.aiCompletionEnabled
        repository.updateSettings { it.copy(aiCompletionEnabled = next) }
        if (!next) {
            _imeState.update { it.copy(aiCompletionSuggestion = null) }
        }
        showQuickActionToast(if (next) "✦ AI 整句补全已开启" else "AI 整句补全已关闭")
    }

    private fun toggleLiveWrite() {
        performKeyFeedback(strong = false)
        val next = !repository.settings.value.liveWriteToEditor
        repository.updateSettings { it.copy(liveWriteToEditor = next) }
        showQuickActionToast(if (next) "✓ 实时写入输入框已开启" else "实时写入输入框已关闭")
    }

    private fun selectPredictionCandidate(index: Int) {
        typingController.selectPredictionCandidate(index)
    }

    private fun selectAiCompletion(@Suppress("UNUSED_PARAMETER") text: String) {
        typingController.selectAiCompletion()
    }

    private fun dismissPredictions() {
        typingController.dismissPredictions()
    }

    override fun currentInputConnection(): InputConnection? = super.getCurrentInputConnection()

    override fun readSystemClipboardText(): String {
        return runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(this)
                ?.toString()
                .orEmpty()
        }.getOrDefault("")
    }

    override fun copyTextToClipboard(text: String) {
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(android.content.ClipData.newPlainText("TypeFree AskAI", text))
        }
    }

    private fun pinCandidateFromBar(word: String) {
        val clean = word.trim()
        if (clean.isEmpty()) return
        performKeyFeedback(strong = true)
        if (typingController.pinCandidate(clean)) {
            showQuickActionToast("📌 已置顶「$clean」")
        }
    }

    private fun unpinCandidateFromBar(word: String) {
        val clean = word.trim()
        if (clean.isEmpty()) return
        performKeyFeedback(strong = false)
        if (typingController.unpinCandidate(clean)) {
            showQuickActionToast("已取消置顶「$clean」")
        }
    }

    private fun blockCandidateFromBar(word: String) {
        val clean = word.trim()
        if (clean.isEmpty()) return
        performKeyFeedback(strong = true)
        if (typingController.blockCandidate(clean)) {
            showQuickActionToast("🚫 已屏蔽「$clean」")
        }
    }

    private fun toggleSingleCharMode() = Unit

    private fun onEnhancedEngineCommitted(committedText: String, @Suppress("UNUSED_PARAMETER") allowAutoLearn: Boolean) {
        if (committedText.isNotEmpty()) {
            typingController.recordExternalCommit(committedText)
            recordKeyboardCommitStatsIfEligible(committedText)
            val undo = ImeLogic.createUndoSnapshot(
                committedText = committedText,
                replacedSelection = ""
            )
            pushUndoSnapshot(undo)
            _imeState.update {
                it.copy(
                    undoSnapshot = undoStack.firstOrNull(),
                    rawSelectedText = "",
                    ignoreSelectionForThisTurn = false
                )
            }
        }
        syncCurrentEditorText()
        if (committedText.isNotEmpty()) {
            typingController.onExternalCommittedTextForV362(committedText)
            typingController.predictionCoordinator.onWordCommitted(
                committedText = committedText,
                isComposing = typingController.isComposing
            )
        }
    }

    private fun onEnhancedEngineUndo() {
        undoStack.removeFirstOrNull()
        _imeState.update { it.copy(undoSnapshot = undoStack.firstOrNull()) }
        syncCurrentEditorText()
    }

    private fun readSurroundingCombinedSafe(ic: InputConnection, windowChars: Int): String {
        val before = runCatching { ic.getTextBeforeCursor(windowChars, 0)?.toString().orEmpty() }.getOrDefault("")
        val sel = runCatching { ic.getSelectedText(0)?.toString().orEmpty() }.getOrDefault("")
        val after = runCatching { ic.getTextAfterCursor(windowChars, 0)?.toString().orEmpty() }.getOrDefault("")
        return before + sel + after
    }

    private fun readExtractedTextSafe(ic: InputConnection): String {
        return runCatching {
            ic.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString().orEmpty()
        }.getOrDefault("")
    }

    private fun syncCurrentEditorText() {
        lastEditorTextSyncMs = System.currentTimeMillis()
        val stateSnap = _imeState.value
        val manualIncognito = repository.settings.value.manualIncognitoMode
        val isIncognito = stateSnap.isIncognitoMode ||
            typingController.isIncognitoMode ||
            manualIncognito ||
            ImeLogic.isIncognitoImeOptions(
                imeOptions = stateSnap.currentImeOptions,
                inputType = stateSnap.currentInputType,
                manualIncognitoMode = manualIncognito
            )
        if (isIncognito || ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType)) {
            if (stateSnap.currentEditorText.isNotEmpty()) {
                _imeState.update { it.copy(currentEditorText = "") }
            }
            return
        }
        val ic = currentInputConnection ?: return
        val surrounding = readSurroundingCombinedSafe(ic, 1000).trim()
        val text = surrounding.ifBlank { readExtractedTextSafe(ic).trim() }
        if (text != stateSnap.currentEditorText) {
            _imeState.update { it.copy(currentEditorText = text) }
        }
    }

    override fun readSelectedTextSafely(): String {
        return try {
            currentInputConnection?.getSelectedText(0)?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    override fun readSurroundingBeforeCursor(maxChars: Int): String {
        return try {
            currentInputConnection?.getTextBeforeCursor(maxChars, 0)?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    override fun readSurroundingAfterCursor(maxChars: Int): String {
        val stateSnap = _imeState.value
        val manualIncognito = repository.settings.value.manualIncognitoMode
        if (stateSnap.isIncognitoMode ||
            typingController.isIncognitoMode ||
            manualIncognito ||
            ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType)
        ) {
            return ""
        }
        return try {
            currentInputConnection?.getTextAfterCursor(maxChars.coerceIn(0, 64), 0)?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    override fun currentTargetPackage(): String = _imeState.value.targetPackage

    override fun currentChatContextForSessionCache(): String {
        val stateSnap = _imeState.value
        val manualIncognito = repository.settings.value.manualIncognitoMode
        if (stateSnap.isIncognitoMode ||
            typingController.isIncognitoMode ||
            manualIncognito ||
            stateSnap.ignoreChatContextForThisTurn ||
            ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType)
        ) {
            return ""
        }
        val chat = stateSnap.capturedChatContext
        if (!chat.hasMessages) return ""
        return chat.messages.takeLast(8).joinToString("\n") { it.text }.takeLast(300)
    }

    override fun isPasswordField(): Boolean {
        return ImeLogic.isPasswordEditorInputType(_imeState.value.currentInputType)
    }

    override fun readFullEditorTextSafely(): String {
        val ic = currentInputConnection ?: return ""
        val extracted = readExtractedTextSafe(ic)
        val surrounding = readSurroundingCombinedSafe(ic, 2000)
        return when {
            extracted.isNotBlank() && surrounding.isNotBlank() ->
                if (extracted.length >= surrounding.length) extracted else surrounding
            extracted.isNotBlank() -> extracted
            else -> surrounding
        }
    }

    override fun archiveWavForHistory(wavFile: File, retention: HistoryRetention): File {
        return WavAudioRecorder.archiveWavForHistory(
            baseDir = filesDir,
            wavFile = wavFile,
            retention = retention
        )
    }

    override fun getLastRecordingWavFile(): File = WavAudioRecorder.getLastRecordingFile(this)

    override fun hasRetryWavFile(): Boolean {
        return try {
            val f = WavAudioRecorder.getLastRecordingFile(this)
            f.exists() && f.length() > 44L
        } catch (_: Exception) {
            false
        }
    }

    override fun performKeyFeedback(strong: Boolean) {
        performHaptic(strong = strong)
        playKeyClickSound()
    }

    private fun playKeyClickSound() {
        if (!repository.settings.value.interactionSounds) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.playSoundEffect(AudioManager.FX_KEY_CLICK)
        } catch (_: Exception) {
        }
    }

    override fun performHaptic(strong: Boolean) {
        if (!repository.settings.value.hapticFeedback) return
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                val duration = if (strong) 20L else 10L
                val amplitude = if (strong) 115 else 60
                vibrator.vibrate(VibrationEffect.createOneShot(duration, amplitude))
            }
        } catch (_: Exception) {
        }
    }
}

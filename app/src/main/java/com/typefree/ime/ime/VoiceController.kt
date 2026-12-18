package com.typefree.ime.ime

import android.view.inputmethod.ExtractedTextRequest
import com.typefree.core.offline.AiTask
import com.typefree.core.offline.AsrRoute
import com.typefree.core.offline.OfflineMode
import com.typefree.core.offline.TextRoute
import com.typefree.ime.audio.WavAudioRecorder
import com.typefree.ime.bubble.CapturedChatContext
import com.typefree.ime.bubble.ChatScreenContextExtractor
import com.typefree.ime.bubble.TypeFreeAccessibilityService
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.DefaultPresets
import com.typefree.ime.data.HistoryRecord
import com.typefree.ime.data.PipelineMode
import com.typefree.ime.data.VoiceIntentMode
import com.typefree.ime.data.stats.TokenFeatureKeys
import com.typefree.ime.data.stats.TokenUsage
import com.typefree.ime.data.SnippetMatcher
import com.typefree.ime.i18n.AppStrings
import com.typefree.ime.network.AiPipelineEngine
import com.typefree.ime.network.PipelineStage
import com.typefree.ime.network.asr.StreamingAsrSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Controller encapsulating microphone recording, streaming ASR preview / live write,
 * ArcTranslate wheel, Speak-to-Edit, Help-me-Write, `==` Ask AI, and voice pipeline execution.
 */
class VoiceController(
    private val host: ImeHostCallbacks,
    private val audioRecorderProvider: () -> WavAudioRecorder,
    private val onExternalCommitToEngine: (String) -> Unit,
    private val onResetComposing: () -> Unit,
    private val chatContextCaptureProvider: (
        expectedPackage: String,
        appName: String,
        settings: AppSettings,
        isIncognitoMode: Boolean,
        isPasswordInput: Boolean,
        ignoreChatContextForTurn: Boolean
    ) -> CapturedChatContext = { pkg, app, s, inc, pwd, ign ->
        TypeFreeAccessibilityService.captureChatContextIfAvailable(pkg, app, s, inc, pwd, ign)
    },
    private val onFlushFlypy14Composing: () -> Unit = {},
    private val flypy14ComposingSnapshotProvider: () -> Flypy14VoiceGuard.ComposingState = {
        Flypy14VoiceGuard.ComposingState.fromUiState(host.stateFlow.value)
    },
    private val flypy14VoiceGuard: Flypy14VoiceGuard = Flypy14VoiceGuard(),
    private val onShowProtectedVoiceHint: (String) -> Unit = { message ->
        host.showQuickActionToast(message)
    }
) {
    private var activePipelineJob: Job? = null
    private var activeStreamingSession: StreamingAsrSession? = null
    private var streamingPreviewJob: Job? = null
    private var handsFreeSilenceJob: Job? = null
    private var toastDismissJob: Job? = null
    private var activeComposer: StreamingComposer? = null
    private var preSessionSurroundingContext: String = ""
    private var lastKnownSelectionStart: Int = 0
    private var lastKnownSelectionEnd: Int = 0

    @Volatile
    var micPressDownTimeMs: Long = 0L
        private set

    fun warmVoiceConnectionsInBackground() {
        val snap = host.repository.settings.value
        if (snap.offlineConfig.mode != OfflineMode.OFF) {
            host.aiEngine.preBindLocalAiIfNeeded(
                settings = snap,
                prewarmAsr = true,
                prewarmSlm = false
            )
        }
        if (!host.aiEngine.isEgressAllowed(snap)) {
            return
        }
        host.scope.launch {
            runCatching {
                host.aiEngine.prewarmLiveStreamingIfNeeded(snap)
                host.aiEngine.prewarmEndpoints(snap)
            }
        }
    }

    fun openOrRestoreVoicePenPanel() {
        host.performKeyFeedback(strong = false)
        cancelFlypy14VoiceIfActive()
        onResetComposing()
        val stateSnap = host.stateFlow.value
        val isPassword = ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType)
        val editorDraft = if (isPassword) {
            ""
        } else {
            host.readFullEditorTextSafely().trim().ifBlank { stateSnap.currentEditorText.trim() }
        }
        val isSocialPkg = com.typefree.ime.ime.panels.HelpWriteChipFilter.isSocialContentPackage(stateSnap.targetPackage)
        val defaultPreset = if (isSocialPkg && editorDraft.isBlank()) {
            com.typefree.ime.ime.panels.HelpWriteChipFilter.creativeGenres.firstOrNull { it.id == "genre_seed_note" }
        } else {
            null
        }

        host.stateFlow.update { prev ->
            if (prev.rawSelectedText.isNotBlank()) {
                prev.copy(
                    tabMode = KeyboardTabMode.VOICE,
                    ignoreSelectionForThisTurn = false,
                    voiceSubPanel = VoiceSubPanel.SPEAK_TO_EDIT,
                    activeIntentMode = VoiceIntentMode.SPEAK_TO_EDIT,
                    capturedChatContext = CapturedChatContext(),
                    ignoreChatContextForThisTurn = false,
                    showChatContextDisclosurePrompt = false,
                    currentEditorText = editorDraft,
                    selectedHelpWritePreset = null,
                    bigBangClipboardItem = null,
                    isClipboardOpen = false,
                    isToolPanelOpen = false,
                    isPunctuationStripOpen = false,
                    isStylePickerExpanded = false,
                    flypyComposingCode = "",
                    preeditDisplay = "",
                    flypyCandidates = emptyList(),
                    isFlypyCandidateSheetExpanded = false
                )
            } else {
                prev.copy(
                    tabMode = KeyboardTabMode.VOICE,
                    voiceSubPanel = VoiceSubPanel.HELP_ME_WRITE,
                    activeIntentMode = VoiceIntentMode.HELP_ME_WRITE,
                    capturedChatContext = CapturedChatContext(),
                    ignoreChatContextForThisTurn = false,
                    showChatContextDisclosurePrompt = false,
                    currentEditorText = editorDraft,
                    selectedHelpWritePreset = defaultPreset,
                    bigBangClipboardItem = null,
                    isClipboardOpen = false,
                    isToolPanelOpen = false,
                    isPunctuationStripOpen = false,
                    isStylePickerExpanded = false,
                    flypyComposingCode = "",
                    preeditDisplay = "",
                    flypyCandidates = emptyList(),
                    isFlypyCandidateSheetExpanded = false
                )
            }
        }
    }

    fun acceptChatContextDisclosure() {
        host.performKeyFeedback(strong = false)
        val updatedSettings = host.repository.settings.value.copy(
            chatContextReplyEnabled = true,
            chatContextDisclosureAccepted = true,
            chatContextDisclosureDismissed = false
        )
        host.repository.updateSettings {
            it.copy(
                chatContextReplyEnabled = true,
                chatContextDisclosureAccepted = true,
                chatContextDisclosureDismissed = false
            )
        }
        val stateSnap = host.stateFlow.value
        val isPassword = ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType)
        val captured = chatContextCaptureProvider(
            stateSnap.targetPackage,
            stateSnap.targetAppName,
            updatedSettings,
            stateSnap.isIncognitoMode,
            isPassword,
            false
        )
        host.stateFlow.update {
            it.copy(
                capturedChatContext = captured,
                ignoreChatContextForThisTurn = false,
                showChatContextDisclosurePrompt = false
            )
        }
    }

    fun declineChatContextDisclosure() {
        host.performKeyFeedback(strong = false)
        host.repository.updateSettings {
            it.copy(
                chatContextReplyEnabled = false,
                chatContextDisclosureAccepted = false,
                chatContextDisclosureDismissed = true
            )
        }
        host.stateFlow.update {
            it.copy(
                capturedChatContext = CapturedChatContext(
                    packageName = it.targetPackage,
                    appName = it.targetAppName
                ),
                ignoreChatContextForThisTurn = false,
                showChatContextDisclosurePrompt = false
            )
        }
    }

    fun toggleIgnoreChatContextForTurn() {
        host.performKeyFeedback(strong = false)
        host.stateFlow.update {
            it.copy(ignoreChatContextForThisTurn = !it.ignoreChatContextForThisTurn)
        }
    }

    fun toggleHelpWritePreset(preset: HelpWritePromptPreset) {
        val curr = host.stateFlow.value
        val currPhase = curr.voicePhase
        if (currPhase is VoicePhase.Recording || currPhase is VoicePhase.Processing) return
        if (preset.id == "transform_generate_reply") {
            val isPassword = ImeLogic.isPasswordEditorInputType(curr.currentInputType)
            val liveDraft = if (isPassword) {
                ""
            } else {
                host.readFullEditorTextSafely().trim().ifBlank { curr.currentEditorText.trim() }
            }
            if (liveDraft.isNotBlank()) {
                runHelpWriteDraftTransform(preset)
                return
            }
        }
        host.performKeyFeedback(strong = false)
        host.stateFlow.update { state ->
            val nextSelected = if (state.selectedHelpWritePreset?.id == preset.id) null else preset
            state.copy(selectedHelpWritePreset = nextSelected)
        }
    }

    fun runSelectedHelpWritePresetDirect() {
        val selected = host.stateFlow.value.selectedHelpWritePreset ?: return
        runHelpWritePreset(selected)
    }

    fun closeVoiceSubPanel() {
        host.performKeyFeedback(strong = false)
        if (host.stateFlow.value.voicePhase is VoicePhase.Recording ||
            host.stateFlow.value.voicePhase is VoicePhase.Processing
        ) {
            cancelRecordingOrProcessing()
        }
        host.stateFlow.update {
            it.copy(
                tabMode = KeyboardTabMode.QWERTY,
                voiceSubPanel = VoiceSubPanel.NONE,
                activeIntentMode = VoiceIntentMode.DICTATE,
                capturedChatContext = CapturedChatContext(),
                ignoreChatContextForThisTurn = false,
                showChatContextDisclosurePrompt = false,
                selectedHelpWritePreset = null
            )
        }
    }

    fun dismissSpeakToEditForTurn() {
        host.performKeyFeedback(strong = false)
        if (host.stateFlow.value.voicePhase is VoicePhase.Recording ||
            host.stateFlow.value.voicePhase is VoicePhase.Processing
        ) {
            cancelRecordingOrProcessing()
        }
        host.stateFlow.update {
            it.copy(
                tabMode = KeyboardTabMode.QWERTY,
                ignoreSelectionForThisTurn = true,
                voiceSubPanel = VoiceSubPanel.NONE,
                activeIntentMode = VoiceIntentMode.DICTATE
            )
        }
    }

    fun selectTranslateLanguage(language: String) {
        if (language.isBlank()) return
        host.performKeyFeedback(strong = false)
        host.repository.updateSettings {
            it.copy(activeTranslateTarget = language)
        }
        host.stateFlow.update {
            it.copy(arcSelectedLanguage = language)
        }
    }

    fun togglePunctuationStrip() {
        host.performKeyFeedback(strong = false)
        host.stateFlow.update {
            it.copy(
                isPunctuationStripOpen = !it.isPunctuationStripOpen,
                isStylePickerExpanded = false
            )
        }
    }

    fun enterArcTranslateMode(startedFromHandsFree: Boolean) {
        val curr = host.stateFlow.value
        if (curr.voicePhase !is VoicePhase.Recording) return
        val settings = host.repository.settings.value
        val defaultLang = settings.activeTranslateTarget.ifBlank {
            settings.translationTargets.firstOrNull() ?: DefaultPresets.defaultTranslationTargets().first()
        }
        activeComposer?.cancelSession(rollbackWrittenText = true)
        activeComposer = null
        host.performHaptic(strong = false)
        host.stateFlow.update {
            it.copy(
                isArcTranslateActive = true,
                arcStartedFromHandsFree = startedFromHandsFree,
                isArcCancelHovered = false,
                arcSelectedLanguage = defaultLang,
                activeIntentMode = VoiceIntentMode.TRANSLATE,
                isPunctuationStripOpen = false,
                isStylePickerExpanded = false,
                liveWriteStatus = LiveWriteUiStatus.INACTIVE
            )
        }
    }

    fun updateArcTranslateSelection(language: String, cancelHovered: Boolean) {
        val prev = host.stateFlow.value
        if (!prev.isArcTranslateActive) return
        val changed = prev.arcSelectedLanguage != language || prev.isArcCancelHovered != cancelHovered
        if (!changed) return

        host.performHaptic(strong = false)
        host.stateFlow.update {
            it.copy(
                arcSelectedLanguage = language,
                isArcCancelHovered = cancelHovered
            )
        }
    }

    fun releaseArcTranslate() {
        val snapshot = host.stateFlow.value
        micPressDownTimeMs = 0L
        if (!snapshot.isArcTranslateActive) {
            handleMicPressUp()
            return
        }

        if (snapshot.isArcCancelHovered) {
            cancelRecordingOrProcessing()
            return
        }

        val chosenLang = snapshot.arcSelectedLanguage.ifBlank {
            host.repository.settings.value.activeTranslateTarget.ifBlank { "English (US)" }
        }
        host.repository.updateSettings {
            it.copy(activeTranslateTarget = chosenLang)
        }

        val recorder = runCatching { audioRecorderProvider() }.getOrNull()
        if (ImeLogic.shouldLockArcIntoHandsFree(snapshot.arcStartedFromHandsFree)) {
            host.performHaptic(strong = false)
            recorder?.clearSilencePrefix(skipHapticMs = 120L)
            host.stateFlow.update {
                it.copy(
                    voicePhase = VoicePhase.Recording(isHandsFree = true),
                    isArcTranslateActive = false,
                    arcStartedFromHandsFree = false,
                    isArcCancelHovered = false,
                    arcSelectedLanguage = chosenLang,
                    activeIntentMode = VoiceIntentMode.TRANSLATE
                )
            }
            startHandsFreeSilenceMonitor()
        } else {
            host.performKeyFeedback(strong = true)
            host.stateFlow.update {
                it.copy(
                    isArcTranslateActive = false,
                    arcStartedFromHandsFree = false,
                    isArcCancelHovered = false,
                    arcSelectedLanguage = chosenLang,
                    activeIntentMode = VoiceIntentMode.TRANSLATE
                )
            }
            stopRecordingAndRunPipeline(
                intentOverride = VoiceIntentMode.TRANSLATE,
                translateLangOverride = chosenLang
            )
        }
    }

    fun handleFlypy14VoiceDown() {
        val currentPhase = host.stateFlow.value.voicePhase
        if (currentPhase is VoicePhase.Processing || currentPhase is VoicePhase.Recording) return

        val audioRecorder = audioRecorderProvider()
        if (!audioRecorder.hasRecordPermission()) {
            host.performHaptic(strong = true)
            host.stateFlow.update {
                it.copy(
                    voicePhase = VoicePhase.Error(
                        message = "尚未授予麦克风录音权限，请先授权后使用",
                        canRetryAudio = false,
                        needsApiSetup = false,
                        needsMicPermission = true
                    )
                )
            }
            return
        }

        val stateSnap = host.stateFlow.value
        val composing = flypy14ComposingSnapshotProvider()
        val turn = flypy14VoiceGuard.beginPress(
            sessionToken = stateSnap.inputSessionToken,
            editorFieldId = host.currentEditorFieldId(),
            composing = composing
        )
        startVoicePressDown(
            intentMode = VoiceIntentMode.DICTATE,
            flypy14Turn = turn
        )
    }

    fun handleFlypy14VoiceUp() {
        val turn = flypy14VoiceGuard.consumeRecordingForStop() ?: return
        micPressDownTimeMs = 0L
        val phase = host.stateFlow.value.voicePhase
        if (phase !is VoicePhase.Recording || phase.isHandsFree) {
            flypy14VoiceGuard.markFailed(turn.turnId)
            return
        }
        host.performKeyFeedback(strong = false)
        stopRecordingAndRunPipelineInternal(
            intentOverride = if (turn.protectComposing) VoiceIntentMode.DICTATE else null,
            translateLangOverride = null,
            flypy14Turn = turn
        )
    }

    fun handleFlypy14VoiceCancel() {
        if (flypy14VoiceGuard.cancelActiveTurn() == null) return
        cancelRecordingOrProcessing()
    }

    fun cancelFlypy14VoiceIfActive(): Boolean {
        if (flypy14VoiceGuard.cancelActiveTurn() == null) return false
        micPressDownTimeMs = 0L
        handsFreeSilenceJob?.cancel()
        handsFreeSilenceJob = null
        abortActiveStreamingSession()
        activeComposer?.cancelSession(rollbackWrittenText = false)
        activeComposer = null
        activePipelineJob?.cancel()
        activePipelineJob = null
        val audioRecorder = runCatching { audioRecorderProvider() }.getOrNull()
        if (audioRecorder != null) {
            host.scope.launch {
                audioRecorder.cancelRecording()
            }
        }
        host.stateFlow.update { prev ->
            val nextPhase = if (prev.voicePhase is VoicePhase.Recording || prev.voicePhase is VoicePhase.Processing) {
                VoicePhase.Idle
            } else {
                prev.voicePhase
            }
            prev.copy(
                voicePhase = nextPhase,
                isArcTranslateActive = false,
                arcStartedFromHandsFree = false,
                isArcCancelHovered = false,
                streamingPartialPreview = "",
                liveWriteStatus = LiveWriteUiStatus.INACTIVE
            )
        }
        return true
    }

    private fun finishProtectedFlypy14Failure(
        hintMessage: String,
        wavFileToDelete: File? = null
    ) {
        if (wavFileToDelete != null) {
            runCatching { wavFileToDelete.delete() }
        }
        host.stateFlow.update {
            it.copy(
                voicePhase = VoicePhase.Idle,
                isArcTranslateActive = false,
                arcStartedFromHandsFree = false,
                isArcCancelHovered = false,
                streamingPartialPreview = "",
                hasCachedAudioForRetry = false,
                liveWriteStatus = LiveWriteUiStatus.INACTIVE
            )
        }
        onShowProtectedVoiceHint(hintMessage)
    }

    fun handleMicPressDown(intentMode: VoiceIntentMode = VoiceIntentMode.DICTATE) {
        startVoicePressDown(intentMode = intentMode, flypy14Turn = null)
    }

    private fun startVoicePressDown(
        intentMode: VoiceIntentMode,
        flypy14Turn: Flypy14VoiceGuard.Turn?
    ) {
        val currentPhase = host.stateFlow.value.voicePhase
        if (currentPhase is VoicePhase.Processing) {
            flypy14Turn?.let { flypy14VoiceGuard.markFailed(it.turnId) }
            return
        }
        if (currentPhase is VoicePhase.Recording && (currentPhase.isHandsFree || flypy14Turn != null)) {
            flypy14Turn?.let { flypy14VoiceGuard.markFailed(it.turnId) }
            return
        }
        if (flypy14Turn == null) {
            flypy14VoiceGuard.invalidateAll()
        }

        host.tryAutoLearnFromRecentEdit()
        toastDismissJob?.cancel()

        val defaultTranslateLang = host.repository.settings.value.activeTranslateTarget
        host.stateFlow.update {
            it.copy(
                activeIntentMode = intentMode,
                isArcTranslateActive = false,
                arcStartedFromHandsFree = false,
                isArcCancelHovered = false,
                arcSelectedLanguage = defaultTranslateLang,
                isPunctuationStripOpen = false,
                isStylePickerExpanded = false,
                isHistoryDrawerOpen = false
            )
        }

        val audioRecorder = audioRecorderProvider()
        if (!audioRecorder.hasRecordPermission()) {
            flypy14Turn?.let { flypy14VoiceGuard.markFailed(it.turnId) }
            micPressDownTimeMs = 0L
            host.performHaptic(strong = true)
            host.stateFlow.update {
                it.copy(
                    voicePhase = VoicePhase.Error(
                        message = "尚未授予麦克风录音权限，请先授权后使用",
                        canRetryAudio = false,
                        needsApiSetup = false,
                        needsMicPermission = true
                    )
                )
            }
            return
        }

        // Fire tactile feedback BEFORE opening AudioRecord so speaker click / motor hum isn't recorded
        host.performHaptic(strong = true)

        abortActiveStreamingSession()
        handsFreeSilenceJob?.cancel()
        handsFreeSilenceJob = null
        activeComposer?.cancelSession(rollbackWrittenText = false)
        activeComposer = null

        val settingsSnap = host.repository.settings.value
        val prevState = host.stateFlow.value
        val protectComposing = flypy14Turn?.protectComposing == true
        val liveSelected = host.readSelectedTextSafely().ifBlank { prevState.rawSelectedText }
        val effectiveSelected = if (prevState.ignoreSelectionForThisTurn) "" else liveSelected
        val resolvedStartIntent = when {
            protectComposing -> VoiceIntentMode.DICTATE
            intentMode != VoiceIntentMode.DICTATE -> intentMode
            effectiveSelected.isNotBlank() -> VoiceIntentMode.SPEAK_TO_EDIT
            else -> VoiceIntentMode.DICTATE
        }
        preSessionSurroundingContext = host.readSurroundingBeforeCursor(80)

        val startTask = when (resolvedStartIntent) {
            VoiceIntentMode.DICTATE -> AiTask.DICTATE
            VoiceIntentMode.SPEAK_TO_EDIT -> AiTask.SPEAK_TO_EDIT
            VoiceIntentMode.HELP_ME_WRITE -> AiTask.HELP_ME_WRITE
            VoiceIntentMode.TRANSLATE -> AiTask.TRANSLATE
        }
        val startRoutePlan = host.aiEngine.resolveRoutePlan(
            task = startTask,
            settings = settingsSnap,
            isSecureField = ImeLogic.isPasswordEditorInputType(prevState.currentInputType)
        )
        if (settingsSnap.offlineConfig.mode != OfflineMode.OFF) {
            host.aiEngine.preBindLocalAiIfNeeded(
                settings = settingsSnap,
                prewarmAsr = startRoutePlan.asr is AsrRoute.Local,
                prewarmSlm = startRoutePlan.text is TextRoute.Local
            )
        }

        val streamSession = host.aiEngine.openLiveStreamingSession(
            settings = settingsSnap,
            routePlan = startRoutePlan
        )
        val enableLiveWrite = !protectComposing && StreamingComposer.shouldEnableLiveWrite(
            settings = settingsSnap,
            intentMode = resolvedStartIntent,
            effectiveSelectedText = effectiveSelected,
            hasStreamingSession = streamSession != null,
            targetPackage = prevState.targetPackage,
            isFloatingBubbleChannel = false,
            routePlan = startRoutePlan
        )

        val startRes = audioRecorder.startRecording(
            scope = host.scope,
            onStreamChunk = if (streamSession != null) {
                { pcmChunk -> streamSession.sendPcmFrame(pcmChunk) }
            } else {
                null
            },
            onSilencePrefixCleared = {
                streamSession?.resetPrefix()
                activeComposer?.cancelSession(rollbackWrittenText = true)
                host.stateFlow.update {
                    it.copy(
                        streamingPartialPreview = "",
                        liveWriteStatus = activeComposer?.uiStatus ?: LiveWriteUiStatus.INACTIVE
                    )
                }
            },
            pauseMediaPlayback = settingsSnap.pauseMediaWhileRecording,
            whisperMode = settingsSnap.whisperModeEnabled
        )
        startRes.fold(
            onSuccess = {
                if (flypy14Turn != null && flypy14VoiceGuard.markRecordingStarted(flypy14Turn.turnId) == null) {
                    streamSession?.cancel()
                    host.scope.launch { audioRecorder.cancelRecording() }
                    return
                }
                micPressDownTimeMs = System.currentTimeMillis()
                activeStreamingSession = streamSession
                if (enableLiveWrite) {
                    onResetComposing()
                    val anchor = resolveCurrentCursorAnchor()
                    val composer = StreamingComposer(
                        editorBridge = InputConnectionEditorBridge { host.currentInputConnection() }
                    )
                    composer.startSession(
                        anchorCursor = anchor,
                        smartDirectMode = StreamingComposer.isSmartDirectDictation(
                            settings = settingsSnap,
                            intentMode = resolvedStartIntent,
                            routePlan = startRoutePlan
                        )
                    )
                    activeComposer = composer
                } else {
                    activeComposer = null
                }

                if (streamSession != null) {
                    streamingPreviewJob = host.scope.launch {
                        streamSession.transcript.collect { liveTranscript ->
                            val composer = activeComposer
                            if (composer != null && composer.isActive) {
                                composer.onTranscriptUpdate(liveTranscript)
                                host.stateFlow.update {
                                    it.copy(
                                        streamingPartialPreview = liveTranscript.fullText,
                                        liveWriteStatus = composer.uiStatus
                                    )
                                }
                            } else {
                                host.stateFlow.update {
                                    it.copy(streamingPartialPreview = liveTranscript.fullText)
                                }
                            }
                        }
                    }
                }
                // Warm up LLM / HTTP STT TCP+TLS sockets during the first ~250ms of speaking (skipped in OFFLINE_ONLY)
                if (startRoutePlan.egressAllowed) {
                    host.scope.launch {
                        host.aiEngine.prewarmEndpoints(settingsSnap)
                    }
                }
                host.stateFlow.update {
                    it.copy(
                        voicePhase = VoicePhase.Recording(isHandsFree = false),
                        streamingPartialPreview = "",
                        liveWriteStatus = activeComposer?.uiStatus ?: LiveWriteUiStatus.INACTIVE
                    )
                }
            },
            onFailure = { err ->
                flypy14Turn?.let { flypy14VoiceGuard.markFailed(it.turnId) }
                streamSession?.cancel()
                activeComposer = null
                micPressDownTimeMs = 0L
                host.performHaptic(strong = true)
                if (protectComposing) {
                    finishProtectedFlypy14Failure(hintMessage = PROTECTED_VOICE_FAILED_HINT)
                    return
                }
                val errorPhase = ImeLogic.classifyErrorFlags(
                    errorMessage = err.message ?: "无法启动麦克风录音",
                    hasCachedAudio = host.hasRetryWavFile(),
                    hasMicPermission = audioRecorder.hasRecordPermission()
                )
                host.stateFlow.update {
                    it.copy(
                        voicePhase = errorPhase,
                        streamingPartialPreview = "",
                        liveWriteStatus = LiveWriteUiStatus.INACTIVE
                    )
                }
            }
        )
    }

    fun abortActiveStreamingSession() {
        streamingPreviewJob?.cancel()
        streamingPreviewJob = null
        activeStreamingSession?.cancel()
        activeStreamingSession = null
    }

    fun handleMicPressUp() {
        if (host.stateFlow.value.isArcTranslateActive) {
            releaseArcTranslate()
            return
        }

        val downTime = micPressDownTimeMs
        micPressDownTimeMs = 0L
        val phase = host.stateFlow.value.voicePhase
        if (downTime <= 0L || phase !is VoicePhase.Recording || phase.isHandsFree) {
            return
        }

        val heldDurationMs = System.currentTimeMillis() - downTime
        val isFromQwertyTopBar = host.stateFlow.value.tabMode == KeyboardTabMode.QWERTY
        if (isFromQwertyTopBar || ImeLogic.isPressAndHoldGesture(heldDurationMs)) {
            host.performKeyFeedback(strong = false)
            stopRecordingAndRunPipeline()
        } else {
            host.performHaptic(strong = false)
            host.stateFlow.update {
                it.copy(voicePhase = VoicePhase.Recording(isHandsFree = true))
            }
            startHandsFreeSilenceMonitor()
        }
    }

    private fun startHandsFreeSilenceMonitor() {
        handsFreeSilenceJob?.cancel()
        val recorder = runCatching { audioRecorderProvider() }.getOrNull() ?: return
        handsFreeSilenceJob = host.scope.launch {
            var lastVoiceActivityAtMs = System.currentTimeMillis()
            val ampCollectorJob = launch {
                recorder.amplitudes.collect { amps ->
                    if (!isSilentAmplitudeFrame(amps)) {
                        lastVoiceActivityAtMs = System.currentTimeMillis()
                    }
                }
            }
            try {
                while (true) {
                    delay(200L)
                    val curr = host.stateFlow.value
                    val phase = curr.voicePhase
                    if (phase !is VoicePhase.Recording || !phase.isHandsFree) {
                        break
                    }
                    if (curr.isArcTranslateActive) {
                        lastVoiceActivityAtMs = System.currentTimeMillis()
                        continue
                    }
                    if (!isSilentAmplitudeFrame(recorder.amplitudes.value)) {
                        lastVoiceActivityAtMs = System.currentTimeMillis()
                        continue
                    }
                    if (System.currentTimeMillis() - lastVoiceActivityAtMs >= HANDS_FREE_SILENCE_AUTO_STOP_MS) {
                        finishHandsFreeRecording()
                        break
                    }
                }
            } finally {
                ampCollectorJob.cancel()
            }
        }
    }

    private fun resolveCurrentCursorAnchor(): Int {
        val ic = host.currentInputConnection()
        if (ic != null) {
            val extracted = runCatching { ic.getExtractedText(ExtractedTextRequest(), 0) }.getOrNull()
            if (extracted != null && extracted.selectionStart >= 0) {
                return extracted.selectionStart
            }
            val before = runCatching { ic.getTextBeforeCursor(4000, 0) }.getOrNull()
            if (before != null) {
                return before.length
            }
        }
        return lastKnownSelectionStart.coerceAtLeast(0)
    }

    fun finishHandsFreeRecording() {
        val snapshot = host.stateFlow.value
        if (snapshot.voicePhase !is VoicePhase.Recording) return
        host.performKeyFeedback(strong = true)
        if (snapshot.activeIntentMode == VoiceIntentMode.TRANSLATE) {
            val targetLang = snapshot.arcSelectedLanguage.ifBlank {
                host.repository.settings.value.activeTranslateTarget
            }
            stopRecordingAndRunPipeline(
                intentOverride = VoiceIntentMode.TRANSLATE,
                translateLangOverride = targetLang
            )
        } else {
            stopRecordingAndRunPipeline()
        }
    }

    fun cancelRecordingOrProcessing() {
        host.performKeyFeedback(strong = false)
        flypy14VoiceGuard.cancelActiveTurn()
        micPressDownTimeMs = 0L
        handsFreeSilenceJob?.cancel()
        handsFreeSilenceJob = null
        abortActiveStreamingSession()
        activeComposer?.cancelSession(rollbackWrittenText = true)
        activeComposer = null
        activePipelineJob?.cancel()
        activePipelineJob = null
        val audioRecorder = runCatching { audioRecorderProvider() }.getOrNull()
        if (audioRecorder != null) {
            host.scope.launch {
                audioRecorder.cancelRecording()
            }
        }
        host.stateFlow.update {
            it.copy(
                voicePhase = VoicePhase.Idle,
                isArcTranslateActive = false,
                arcStartedFromHandsFree = false,
                isArcCancelHovered = false,
                streamingPartialPreview = "",
                liveWriteStatus = LiveWriteUiStatus.INACTIVE
            )
        }
    }

    fun stopRecordingAndRunPipeline(
        intentOverride: VoiceIntentMode? = null,
        translateLangOverride: String? = null
    ) {
        stopRecordingAndRunPipelineInternal(
            intentOverride = intentOverride,
            translateLangOverride = translateLangOverride,
            flypy14Turn = null
        )
    }

    private fun stopRecordingAndRunPipelineInternal(
        intentOverride: VoiceIntentMode? = null,
        translateLangOverride: String? = null,
        flypy14Turn: Flypy14VoiceGuard.Turn? = null
    ) {
        val turnId = flypy14Turn?.turnId
        val protectComposing = flypy14Turn?.protectComposing == true
        val liveSession = activeStreamingSession
        activeStreamingSession = null
        streamingPreviewJob?.cancel()
        streamingPreviewJob = null
        handsFreeSilenceJob?.cancel()
        handsFreeSilenceJob = null

        val audioRecorder = audioRecorderProvider()
        activePipelineJob?.cancel()
        activePipelineJob = host.scope.launch {
            val stopResult = audioRecorder.stopRecording()
            if (turnId != null && !flypy14VoiceGuard.isTurnActive(turnId)) {
                liveSession?.cancel()
                return@launch
            }
            stopResult.fold(
                onSuccess = { recorded ->
                    var preTranscribed: String? = null
                    var tailWaitMs = 0L

                    if (liveSession != null) {
                        host.stateFlow.update {
                            it.copy(
                                voicePhase = VoicePhase.Processing(stageText = "收尾识别中..."),
                                isArcTranslateActive = false,
                                arcStartedFromHandsFree = false,
                                isArcCancelHovered = false,
                                streamingPartialPreview = ""
                            )
                        }
                        val tailStart = System.currentTimeMillis()
                        val streamRes = liveSession.finishAndAwaitFinal(timeoutMs = 1200L)
                        tailWaitMs = (System.currentTimeMillis() - tailStart).coerceAtLeast(0L)
                        if (turnId != null && !flypy14VoiceGuard.isTurnActive(turnId)) {
                            return@launch
                        }

                        val streamErr = streamRes.exceptionOrNull()
                        if (streamErr is IllegalStateException) {
                            if (turnId != null && !flypy14VoiceGuard.markFailed(turnId)) return@launch
                            activeComposer?.cancelSession(rollbackWrittenText = true)
                            activeComposer = null
                            if (protectComposing) {
                                finishProtectedFlypy14Failure(
                                    hintMessage = PROTECTED_VOICE_FAILED_HINT,
                                    wavFileToDelete = recorded.wavFile
                                )
                                return@launch
                            }
                            val errorPhase = ImeLogic.classifyErrorFlags(
                                errorMessage = streamErr.message ?: "请先完成语音 API 配置",
                                hasCachedAudio = recorded.wavFile.exists(),
                                hasMicPermission = audioRecorder.hasRecordPermission()
                            )
                            host.stateFlow.update {
                                it.copy(
                                    voicePhase = errorPhase,
                                    hasCachedAudioForRetry = errorPhase.canRetryAudio,
                                    liveWriteStatus = LiveWriteUiStatus.INACTIVE
                                )
                            }
                            return@launch
                        }

                        val candidate = streamRes.getOrNull()?.trim().orEmpty()
                        if (candidate.isNotEmpty() && !AiPipelineEngine.isHallucinatedSilence(candidate)) {
                            preTranscribed = candidate
                        }
                    }

                    if (preTranscribed == null && !recorded.hasValidSpeech) {
                        liveSession?.cancel()
                        if (turnId != null && !flypy14VoiceGuard.markFailed(turnId)) return@launch
                        activeComposer?.cancelSession(rollbackWrittenText = true)
                        activeComposer = null
                        if (protectComposing) {
                            finishProtectedFlypy14Failure(
                                hintMessage = PROTECTED_VOICE_SILENCE_HINT,
                                wavFileToDelete = recorded.wavFile
                            )
                            return@launch
                        }
                        val errorPhase = ImeLogic.classifyErrorFlags(
                            errorMessage = "未检测到清晰说话声，请靠近麦克风重试",
                            hasCachedAudio = false,
                            hasMicPermission = audioRecorder.hasRecordPermission()
                        )
                        host.stateFlow.update {
                            it.copy(
                                voicePhase = errorPhase,
                                isArcTranslateActive = false,
                                arcStartedFromHandsFree = false,
                                isArcCancelHovered = false,
                                streamingPartialPreview = "",
                                hasCachedAudioForRetry = false,
                                liveWriteStatus = LiveWriteUiStatus.INACTIVE
                            )
                        }
                        return@launch
                    }

                    executeVoicePipelineOnWav(
                        wavFile = recorded.wavFile,
                        durationMs = recorded.durationMs,
                        intentOverride = intentOverride,
                        translateLangOverride = translateLangOverride,
                        preTranscribedText = preTranscribed,
                        sttTailWaitMs = tailWaitMs,
                        flypy14Turn = flypy14Turn
                    )
                },
                onFailure = { err ->
                    liveSession?.cancel()
                    if (turnId != null && !flypy14VoiceGuard.markFailed(turnId)) return@launch
                    activeComposer?.cancelSession(rollbackWrittenText = true)
                    activeComposer = null
                    if (err is CancellationException) return@launch
                    if (protectComposing) {
                        finishProtectedFlypy14Failure(hintMessage = PROTECTED_VOICE_SILENCE_HINT)
                        return@launch
                    }
                    val errorPhase = ImeLogic.classifyErrorFlags(
                        errorMessage = err.message ?: "录音时间过短，请重试",
                        hasCachedAudio = host.hasRetryWavFile(),
                        hasMicPermission = audioRecorder.hasRecordPermission()
                    )
                    host.stateFlow.update {
                        it.copy(
                            voicePhase = errorPhase,
                            isArcTranslateActive = false,
                            arcStartedFromHandsFree = false,
                            isArcCancelHovered = false,
                            streamingPartialPreview = "",
                            hasCachedAudioForRetry = errorPhase.canRetryAudio,
                            liveWriteStatus = LiveWriteUiStatus.INACTIVE
                        )
                    }
                }
            )
        }
    }

    private suspend fun executeVoicePipelineOnWav(
        wavFile: File,
        durationMs: Long,
        intentOverride: VoiceIntentMode? = null,
        translateLangOverride: String? = null,
        preTranscribedText: String? = null,
        sttTailWaitMs: Long = 0L,
        flypy14Turn: Flypy14VoiceGuard.Turn? = null
    ) {
        val turnId = flypy14Turn?.turnId
        val protectComposing = flypy14Turn?.protectComposing == true
        val settings = host.repository.settings.value
        val snapshot = host.stateFlow.value
        val targetPkg = snapshot.targetPackage
        val targetAppName = snapshot.targetAppName
        val (activeStyle, _) = host.repository.resolveActiveStyle(targetPkg, snapshot.currentInputType)

        val liveSelection = host.readSelectedTextSafely().ifBlank { snapshot.rawSelectedText }
        val effectiveSelected = if (snapshot.ignoreSelectionForThisTurn) "" else liveSelection

        val resolvedIntent = when {
            protectComposing -> VoiceIntentMode.DICTATE
            intentOverride != null -> intentOverride
            snapshot.activeIntentMode == VoiceIntentMode.TRANSLATE -> VoiceIntentMode.TRANSLATE
            snapshot.activeIntentMode == VoiceIntentMode.HELP_ME_WRITE -> VoiceIntentMode.HELP_ME_WRITE
            effectiveSelected.isNotBlank() -> VoiceIntentMode.SPEAK_TO_EDIT
            else -> VoiceIntentMode.DICTATE
        }
        val isSpeakToEdit = resolvedIntent == VoiceIntentMode.SPEAK_TO_EDIT
        val targetTranslateLang = if (resolvedIntent == VoiceIntentMode.TRANSLATE) {
            (translateLangOverride ?: settings.activeTranslateTarget).ifBlank { "English (US)" }
        } else {
            ""
        }

        val composer = activeComposer
        val surroundingContext = if (composer != null && !composer.wasFrozenDuringSession) {
            preSessionSurroundingContext
        } else {
            host.readSurroundingBeforeCursor(80)
        }

        val finishTask = when (resolvedIntent) {
            VoiceIntentMode.DICTATE -> AiTask.DICTATE
            VoiceIntentMode.SPEAK_TO_EDIT -> AiTask.SPEAK_TO_EDIT
            VoiceIntentMode.HELP_ME_WRITE -> AiTask.HELP_ME_WRITE
            VoiceIntentMode.TRANSLATE -> AiTask.TRANSLATE
        }
        val finishRoutePlan = host.aiEngine.resolveRoutePlan(task = finishTask, settings = settings)

        if (composer != null && composer.isActive) {
            if (resolvedIntent != VoiceIntentMode.DICTATE) {
                composer.cancelSession(rollbackWrittenText = true)
                activeComposer = null
            } else {
                val needsPolish = !StreamingComposer.isSmartDirectDictation(
                    settings = settings,
                    intentMode = resolvedIntent,
                    routePlan = finishRoutePlan
                )
                composer.onRecordingFinished(
                    finalRawTranscript = preTranscribedText.orEmpty(),
                    needsPolishing = needsPolish
                )
            }
        }

        val initialStage = when {
            finishRoutePlan.asr is AsrRoute.Local && !preTranscribedText.isNullOrBlank() -> PipelineStage.POLISHING_LLM
            finishRoutePlan.asr is AsrRoute.Local -> PipelineStage.TRANSCRIBING_STT
            settings.pipelineMode == PipelineMode.MULTIMODAL_DIRECT -> PipelineStage.MULTIMODAL_PROCESSING
            !preTranscribedText.isNullOrBlank() -> PipelineStage.POLISHING_LLM
            else -> PipelineStage.TRANSCRIBING_STT
        }

        val isZhLocale = AppStrings.isChinese(settings.appLanguage)
        host.stateFlow.update {
            it.copy(
                voicePhase = VoicePhase.Processing(
                    stageText = ImeLogic.stageDisplayTextForIntent(
                        stage = initialStage,
                        intentMode = resolvedIntent,
                        targetLanguage = targetTranslateLang,
                        isChineseLocale = isZhLocale
                    )
                ),
                isArcTranslateActive = false,
                arcStartedFromHandsFree = false,
                isArcCancelHovered = false,
                streamingPartialPreview = "",
                hasCachedAudioForRetry = if (protectComposing) false else wavFile.exists(),
                liveWriteStatus = activeComposer?.uiStatus ?: LiveWriteUiStatus.INACTIVE
            )
        }

        val activeChatContext = if (resolvedIntent == VoiceIntentMode.HELP_ME_WRITE) {
            snapshot.effectiveChatContextMessages
        } else {
            emptyList()
        }
        val activeChatScreenshot = if (resolvedIntent == VoiceIntentMode.HELP_ME_WRITE) {
            snapshot.effectiveChatScreenshotBase64
        } else {
            ""
        }
        val activeAttitudeInstruction = if (resolvedIntent == VoiceIntentMode.HELP_ME_WRITE) {
            snapshot.selectedHelpWritePreset?.instruction.orEmpty()
        } else {
            ""
        }

        val pipelineResult = host.aiEngine.processVoiceAudio(
            wavFile = wavFile,
            settings = settings,
            activeStyle = activeStyle,
            targetAppName = targetAppName,
            selectedText = if (isSpeakToEdit) effectiveSelected else "",
            surroundingBeforeCursor = surroundingContext,
            intentMode = resolvedIntent,
            translateTargetLanguage = targetTranslateLang.ifBlank { settings.activeTranslateTarget },
            preTranscribedText = preTranscribedText,
            sttTailWaitMs = sttTailWaitMs,
            chatContextMessages = activeChatContext,
            chatContextScreenshotBase64 = activeChatScreenshot,
            attitudeInstruction = activeAttitudeInstruction,
            editorDraft = if (resolvedIntent == VoiceIntentMode.HELP_ME_WRITE) snapshot.currentEditorText.trim() else "",
            onStageChanged = { stage ->
                if (turnId == null || flypy14VoiceGuard.isTurnActive(turnId)) {
                    host.stateFlow.update { curr ->
                        curr.copy(
                            voicePhase = VoicePhase.Processing(
                                stageText = ImeLogic.stageDisplayTextForIntent(
                                    stage = stage,
                                    intentMode = resolvedIntent,
                                    targetLanguage = targetTranslateLang,
                                    isChineseLocale = isZhLocale
                                )
                            )
                        )
                    }
                }
            },
            onRawTranscriptReady = if (
                !protectComposing &&
                resolvedIntent == VoiceIntentMode.DICTATE &&
                composer == null &&
                settings.liveWriteToEditor &&
                effectiveSelected.isBlank()
            ) { rawText ->
                if (SnippetMatcher.matchVoiceTranscript(rawText, settings.snippets) == null) {
                    withContext(host.scope.coroutineContext.minusKey(Job)) {
                        if (turnId != null && !flypy14VoiceGuard.isTurnActive(turnId)) return@withContext
                        if (activeComposer == null) {
                            val anchor = resolveCurrentCursorAnchor()
                            val instantComposer = StreamingComposer(
                                editorBridge = InputConnectionEditorBridge { host.currentInputConnection() }
                            )
                            instantComposer.startSession(
                                anchorCursor = anchor,
                                smartDirectMode = false
                            )
                            instantComposer.onRecordingFinished(
                                finalRawTranscript = rawText,
                                needsPolishing = true
                            )
                            activeComposer = instantComposer
                            host.stateFlow.update { curr ->
                                curr.copy(
                                    liveWriteStatus = instantComposer.uiStatus,
                                    voicePhase = VoicePhase.Processing(stageText = "已先上屏 · 润色中…")
                                )
                            }
                        }
                    }
                }
            } else {
                null
            }
        )

        pipelineResult.fold(
            onSuccess = { exec ->
                val finalOutput = exec.finalOutput
                val displayLatencyMs = ImeLogic.resolveSuccessToastElapsedMs(
                    pipelineLatencyMs = exec.latencyMs,
                    recordingDurationMs = durationMs
                )
                if (flypy14Turn != null) {
                    val committed = withContext(host.scope.coroutineContext.minusKey(Job)) {
                        val currState = host.stateFlow.value
                        val decision = flypy14VoiceGuard.evaluateCommit(
                            turnId = flypy14Turn.turnId,
                            current = Flypy14VoiceGuard.CommitCheckContext(
                                sessionToken = currState.inputSessionToken,
                                editorFieldId = host.currentEditorFieldId(),
                                composing = flypy14ComposingSnapshotProvider(),
                                hasInputConnection = host.currentInputConnection() != null
                            ),
                            finalText = finalOutput
                        )
                        when (decision) {
                            is Flypy14VoiceGuard.CommitDecision.Abort -> {
                                if (decision.reason.isOwnedCurrentTurnFailure) {
                                    activeComposer?.cancelSession(rollbackWrittenText = false)
                                    activeComposer = null
                                    if (protectComposing && decision.reason == Flypy14VoiceGuard.AbortReason.EMPTY_RESULT) {
                                        finishProtectedFlypy14Failure(
                                            hintMessage = PROTECTED_VOICE_SILENCE_HINT,
                                            wavFileToDelete = wavFile
                                        )
                                    } else {
                                        if (protectComposing) {
                                            runCatching { wavFile.delete() }
                                        }
                                        host.stateFlow.update { curr ->
                                            val nextPhase = if (curr.voicePhase is VoicePhase.Processing) {
                                                VoicePhase.Idle
                                            } else {
                                                curr.voicePhase
                                            }
                                            curr.copy(
                                                voicePhase = nextPhase,
                                                hasCachedAudioForRetry = if (protectComposing) false else curr.hasCachedAudioForRetry,
                                                liveWriteStatus = LiveWriteUiStatus.INACTIVE
                                            )
                                        }
                                    }
                                }
                                false
                            }
                            is Flypy14VoiceGuard.CommitDecision.Commit -> {
                                val activeComp = activeComposer
                                activeComposer = null
                                if (decision.flushComposingFirst) {
                                    onFlushFlypy14Composing()
                                    commitPipelineOutput(
                                        finalText = finalOutput,
                                        overwrittenSelection = "",
                                        latencyMs = displayLatencyMs
                                    )
                                } else if (activeComp != null) {
                                    finalizeLiveWriteOutput(
                                        composer = activeComp,
                                        finalText = finalOutput,
                                        rawTranscript = exec.rawTranscript,
                                        latencyMs = displayLatencyMs
                                    )
                                } else {
                                    val overwritten = if (isSpeakToEdit) liveSelection else host.readSelectedTextSafely()
                                    commitPipelineOutput(
                                        finalText = finalOutput,
                                        overwrittenSelection = overwritten,
                                        latencyMs = displayLatencyMs
                                    )
                                }
                                true
                            }
                        }
                    }
                    if (!committed) return
                } else {
                    val activeComp = activeComposer
                    activeComposer = null
                    if (activeComp != null) {
                        finalizeLiveWriteOutput(
                            composer = activeComp,
                            finalText = finalOutput,
                            rawTranscript = exec.rawTranscript,
                            latencyMs = displayLatencyMs
                        )
                    } else {
                        if (resolvedIntent == VoiceIntentMode.HELP_ME_WRITE && snapshot.currentEditorText.isNotBlank()) {
                            replaceFullEditorTextSafely(
                                finalOutput = finalOutput,
                                originalText = snapshot.currentEditorText
                            )
                            host.stateFlow.update {
                                it.copy(
                                    voicePhase = VoicePhase.SuccessToast(
                                        preview = formatSuccessToastPreview(finalOutput),
                                        latencyMs = displayLatencyMs
                                    ),
                                    voiceSubPanel = VoiceSubPanel.NONE,
                                    activeIntentMode = VoiceIntentMode.DICTATE,
                                    currentEditorText = finalOutput,
                                    selectedHelpWritePreset = null,
                                    undoSnapshot = host.peekTopUndoSnapshot(),
                                    rawSelectedText = "",
                                    ignoreSelectionForThisTurn = false,
                                    liveWriteStatus = LiveWriteUiStatus.INACTIVE
                                )
                            }
                            scheduleToastReset()
                        } else {
                            val overwritten = if (isSpeakToEdit) liveSelection else host.readSelectedTextSafely()
                            commitPipelineOutput(
                                finalText = finalOutput,
                                overwrittenSelection = overwritten,
                                latencyMs = displayLatencyMs
                            )
                        }
                    }
                }
                val isIncognito = host.stateFlow.value.isIncognitoMode ||
                    settings.manualIncognitoMode ||
                    ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)
                if (isIncognito) {
                    runCatching { wavFile.delete() }
                } else {
                    recordTokenUsageIfAllowed(
                        usage = exec.tokenUsage,
                        modelName = exec.modelName,
                        featureKey = TokenFeatureKeys.fromVoiceIntent(
                            intent = resolvedIntent,
                            isMultimodalAudio = settings.pipelineMode == PipelineMode.MULTIMODAL_DIRECT
                        ),
                        settings = settings
                    )
                    val historyAudioFile = host.archiveWavForHistory(wavFile, settings.historyRetention)
                    host.repository.addHistory(
                        HistoryRecord(
                            targetAppName = targetAppName,
                            targetPackage = targetPkg,
                            styleName = activeStyle.name,
                            isSpeakToEdit = isSpeakToEdit,
                            intentMode = resolvedIntent,
                            translateTargetLanguage = targetTranslateLang,
                            originalSelectedText = if (isSpeakToEdit) effectiveSelected else "",
                            rawTranscript = exec.rawTranscript,
                            polishedText = finalOutput,
                            durationMs = durationMs,
                            latencyMs = exec.latencyMs,
                            modeLabel = exec.modeSummary,
                            audioFilePath = historyAudioFile.absolutePath,
                            executionSource = exec.executionSource.name
                        )
                    )
                }
                if (host.repository.isImeWindowVisible.value) {
                    warmVoiceConnectionsInBackground()
                }
            },
            onFailure = { err ->
                if (turnId != null && !flypy14VoiceGuard.markFailed(turnId)) return
                activeComposer?.cancelSession(rollbackWrittenText = false)
                activeComposer = null
                if (err is CancellationException) return
                host.performHaptic(strong = true)
                if (protectComposing) {
                    finishProtectedFlypy14Failure(
                        hintMessage = PROTECTED_VOICE_FAILED_HINT,
                        wavFileToDelete = wavFile
                    )
                    return
                }
                val audioRecorder = runCatching { audioRecorderProvider() }.getOrNull()
                val errorPhase = ImeLogic.classifyErrorFlags(
                    errorMessage = err.message ?: "语音处理失败，请检查网络或 API 配置",
                    hasCachedAudio = wavFile.exists(),
                    hasMicPermission = audioRecorder?.hasRecordPermission() == true
                )
                host.stateFlow.update {
                    it.copy(
                        voicePhase = errorPhase,
                        hasCachedAudioForRetry = errorPhase.canRetryAudio,
                        liveWriteStatus = LiveWriteUiStatus.INACTIVE
                    )
                }
            }
        )
    }

    fun runQuickEditChip(chip: QuickEditChip) {
        val currPhase = host.stateFlow.value.voicePhase
        if (currPhase is VoicePhase.Recording || currPhase is VoicePhase.Processing) return

        val liveSelected = host.readSelectedTextSafely().ifBlank { host.stateFlow.value.effectiveSelectedText }
        if (liveSelected.isBlank()) return

        host.performKeyFeedback(strong = false)
        toastDismissJob?.cancel()
        activePipelineJob?.cancel()

        activePipelineJob = host.scope.launch {
            val settings = host.repository.settings.value
            val snapshot = host.stateFlow.value
            val targetPkg = snapshot.targetPackage
            val targetAppName = snapshot.targetAppName
            val (activeStyle, _) = host.repository.resolveActiveStyle(targetPkg, snapshot.currentInputType)

            host.stateFlow.update {
                it.copy(voicePhase = VoicePhase.Processing(stageText = "${chip.label}中..."))
            }

            val transformResult = host.aiEngine.runTextTransform(
                settings = settings,
                activeStyle = activeStyle,
                rawOrSelectedText = liveSelected,
                explicitInstruction = chip.instruction,
                targetAppName = targetAppName
            )

            transformResult.fold(
                onSuccess = { exec ->
                    val finalOutput = exec.finalOutput
                    commitPipelineOutput(
                        finalText = finalOutput,
                        overwrittenSelection = liveSelected,
                        latencyMs = exec.latencyMs
                    )
                    val isQuickEditIncognito = host.stateFlow.value.isIncognitoMode ||
                        settings.manualIncognitoMode ||
                        ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)
                    if (!isQuickEditIncognito) {
                        recordTokenUsageIfAllowed(
                            usage = exec.tokenUsage,
                            modelName = exec.modelName,
                            featureKey = TokenFeatureKeys.SPEAK_TO_EDIT,
                            settings = settings
                        )
                        host.repository.addHistory(
                            HistoryRecord(
                                targetAppName = targetAppName,
                                targetPackage = targetPkg,
                                styleName = activeStyle.name,
                                isSpeakToEdit = true,
                                intentMode = VoiceIntentMode.SPEAK_TO_EDIT,
                                translateTargetLanguage = "",
                                originalSelectedText = liveSelected,
                                rawTranscript = "[快捷改写] ${chip.label}",
                                polishedText = finalOutput,
                                durationMs = 0L,
                                latencyMs = exec.latencyMs,
                                modeLabel = exec.modeSummary,
                                audioFilePath = "",
                                executionSource = exec.executionSource.name
                            )
                        )
                    }
                },
                onFailure = { err ->
                    if (err is CancellationException) return@launch
                    host.performHaptic(strong = true)
                    val audioRecorder = runCatching { audioRecorderProvider() }.getOrNull()
                    val errorPhase = ImeLogic.classifyErrorFlags(
                        errorMessage = err.message ?: "改写失败，请检查网络或 API 配置",
                        hasCachedAudio = false,
                        hasMicPermission = audioRecorder?.hasRecordPermission() == true
                    )
                    host.stateFlow.update { it.copy(voicePhase = errorPhase) }
                }
            )
        }
    }

    fun runHelpWritePreset(preset: HelpWritePromptPreset) {
        val currPhase = host.stateFlow.value.voicePhase
        if (currPhase is VoicePhase.Recording || currPhase is VoicePhase.Processing) return

        host.performKeyFeedback(strong = false)
        toastDismissJob?.cancel()
        activePipelineJob?.cancel()

        activePipelineJob = host.scope.launch {
            val settings = host.repository.settings.value
            val snapshot = host.stateFlow.value
            val targetPkg = snapshot.targetPackage
            val targetAppName = snapshot.targetAppName
            val (activeStyle, _) = host.repository.resolveActiveStyle(targetPkg, snapshot.currentInputType)

            host.stateFlow.update {
                it.copy(voicePhase = VoicePhase.Processing(stageText = "正在起草：${preset.label}..."))
            }

            val activeChatContext = snapshot.effectiveChatContextMessages
            val activeChatScreenshot = snapshot.effectiveChatScreenshotBase64
            val draftInstruction = if (activeChatContext.isNotEmpty() || activeChatScreenshot.isNotBlank()) {
                preset.instruction
            } else {
                "请忽略<selected_text>中的占位文字，直接根据以下写作需求起草完整、自然得体、可直接发送的成稿正文（绝不输出任何寒暄或解释）：${preset.instruction}"
            }

            val transformResult = host.aiEngine.runTextTransform(
                settings = settings,
                activeStyle = activeStyle,
                rawOrSelectedText = preset.label,
                explicitInstruction = draftInstruction,
                targetAppName = targetAppName,
                chatContextMessages = activeChatContext,
                chatContextScreenshotBase64 = activeChatScreenshot
            )

            transformResult.fold(
                onSuccess = { exec ->
                    val finalOutput = exec.finalOutput
                    val existingSel = host.readSelectedTextSafely()
                    commitPipelineOutput(
                        finalText = finalOutput,
                        overwrittenSelection = existingSel,
                        latencyMs = exec.latencyMs
                    )
                    val isPresetIncognito = host.stateFlow.value.isIncognitoMode ||
                        settings.manualIncognitoMode ||
                        ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)
                    if (!isPresetIncognito) {
                        recordTokenUsageIfAllowed(
                            usage = exec.tokenUsage,
                            modelName = exec.modelName,
                            featureKey = TokenFeatureKeys.HELP_ME_WRITE,
                            settings = settings
                        )
                        host.repository.addHistory(
                            HistoryRecord(
                                targetAppName = targetAppName,
                                targetPackage = targetPkg,
                                styleName = activeStyle.name,
                                isSpeakToEdit = false,
                                intentMode = VoiceIntentMode.HELP_ME_WRITE,
                                translateTargetLanguage = "",
                                originalSelectedText = "",
                                rawTranscript = "[帮我写灵感] ${preset.instruction}",
                                polishedText = finalOutput,
                                durationMs = 0L,
                                latencyMs = exec.latencyMs,
                                modeLabel = exec.modeSummary,
                                audioFilePath = "",
                                executionSource = exec.executionSource.name
                            )
                        )
                    }
                },
                onFailure = { err ->
                    if (err is CancellationException) return@launch
                    host.performHaptic(strong = true)
                    val audioRecorder = runCatching { audioRecorderProvider() }.getOrNull()
                    val errorPhase = ImeLogic.classifyErrorFlags(
                        errorMessage = err.message ?: "起草失败，请检查网络或 API 配置",
                        hasCachedAudio = false,
                        hasMicPermission = audioRecorder?.hasRecordPermission() == true
                    )
                    host.stateFlow.update { it.copy(voicePhase = errorPhase) }
                }
            )
        }
    }

    fun retryLastAudio() {
        val currPhase = host.stateFlow.value.voicePhase
        if (currPhase is VoicePhase.Recording || currPhase is VoicePhase.Processing) return

        val wavFile = host.getLastRecordingWavFile()
        if (!wavFile.exists() || wavFile.length() <= 44L) {
            host.stateFlow.update {
                it.copy(
                    voicePhase = VoicePhase.Error(
                        message = "未找到可重试的最近录音文件，请重新说话",
                        canRetryAudio = false,
                        needsApiSetup = false,
                        needsMicPermission = false
                    ),
                    hasCachedAudioForRetry = false
                )
            }
            return
        }

        host.performKeyFeedback(strong = false)
        flypy14VoiceGuard.invalidateAll()
        val estimatedDurationMs =
            ((wavFile.length() - 44L).coerceAtLeast(0L) * 1000L) / (WavAudioRecorder.SAMPLE_RATE * 2L)

        activePipelineJob?.cancel()
        activePipelineJob = host.scope.launch {
            executeVoicePipelineOnWav(wavFile, estimatedDurationMs)
        }
    }

    fun dismissErrorBanner() {
        host.performKeyFeedback(strong = false)
        host.stateFlow.update {
            if (it.voicePhase is VoicePhase.Error) {
                it.copy(voicePhase = VoicePhase.Idle)
            } else {
                it
            }
        }
    }

    private fun finalizeLiveWriteOutput(
        composer: StreamingComposer,
        finalText: String,
        rawTranscript: String,
        latencyMs: Long
    ) {
        val outcome = if (composer.state == StreamingComposer.State.Done &&
            finalText == composer.writtenRawText
        ) {
            ComposerFinalizeOutcome(
                appliedToEditor = true,
                wasFrozen = composer.wasFrozenDuringSession,
                rawWrittenText = composer.writtenRawText,
                finalCommittedText = finalText,
                undoSnapshot = ImeLogic.createUndoSnapshot(
                    committedText = finalText,
                    replacedSelection = ""
                )
            )
        } else {
            composer.applyPolishedResult(
                polishedText = finalText,
                fullRawTranscript = rawTranscript
            )
        }

        if (host.stateFlow.value.capturedChatContext.hasContext) {
            host.clearAutoLearnBaseline()
        } else {
            val fullBufferAfterCommit = host.readFullEditorTextSafely().ifBlank { outcome.finalCommittedText }
            host.onDictationCommittedForAutoLearn(fullBufferAfterCommit)
        }

        host.performHaptic(strong = true)
        if (outcome.finalCommittedText.isNotEmpty()) {
            onExternalCommitToEngine(outcome.finalCommittedText)
        }
        host.pushUndoSnapshot(outcome.undoSnapshot)

        host.stateFlow.update {
            it.copy(
                voicePhase = VoicePhase.SuccessToast(
                    preview = formatSuccessToastPreview(outcome.finalCommittedText.ifBlank { finalText }),
                    latencyMs = latencyMs
                ),
                voiceSubPanel = VoiceSubPanel.NONE,
                activeIntentMode = VoiceIntentMode.DICTATE,
                capturedChatContext = CapturedChatContext(),
                ignoreChatContextForThisTurn = false,
                showChatContextDisclosurePrompt = false,
                selectedHelpWritePreset = null,
                undoSnapshot = host.peekTopUndoSnapshot(),
                rawSelectedText = "",
                ignoreSelectionForThisTurn = false,
                liveWriteStatus = LiveWriteUiStatus.INACTIVE
            )
        }
        scheduleToastReset()
    }

    fun commitPipelineOutput(
        finalText: String,
        overwrittenSelection: String,
        latencyMs: Long
    ) {
        val ic = host.currentInputConnection()
        if (ic != null) {
            ic.beginBatchEdit()
            ic.commitText(finalText, 1)
            ic.endBatchEdit()
        }

        if (host.stateFlow.value.capturedChatContext.hasContext) {
            host.clearAutoLearnBaseline()
        } else {
            val fullBufferAfterCommit = host.readFullEditorTextSafely().ifBlank { finalText }
            host.onDictationCommittedForAutoLearn(fullBufferAfterCommit)
        }

        host.performHaptic(strong = true)
        onExternalCommitToEngine(finalText)
        val undo = ImeLogic.createUndoSnapshot(
            committedText = finalText,
            replacedSelection = overwrittenSelection
        )
        host.pushUndoSnapshot(undo)

        host.stateFlow.update {
            it.copy(
                voicePhase = VoicePhase.SuccessToast(
                    preview = formatSuccessToastPreview(finalText),
                    latencyMs = latencyMs
                ),
                voiceSubPanel = VoiceSubPanel.NONE,
                activeIntentMode = VoiceIntentMode.DICTATE,
                capturedChatContext = CapturedChatContext(),
                ignoreChatContextForThisTurn = false,
                showChatContextDisclosurePrompt = false,
                currentEditorText = finalText,
                selectedHelpWritePreset = null,
                undoSnapshot = host.peekTopUndoSnapshot(),
                rawSelectedText = "",
                ignoreSelectionForThisTurn = false,
                liveWriteStatus = LiveWriteUiStatus.INACTIVE
            )
        }
        scheduleToastReset()
    }

    fun replaceFullEditorTextSafely(finalOutput: String, originalText: String = "") {
        val ic = host.currentInputConnection()
        val currentFull = originalText.ifEmpty { host.readFullEditorTextSafely() }
        if (ic != null) {
            ic.beginBatchEdit()
            val extracted = runCatching {
                ic.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
            }.getOrNull()
            if (extracted?.text != null) {
                ic.setSelection(0, extracted.text.length)
                ic.commitText(finalOutput, 1)
            } else {
                val beforeLen = runCatching {
                    ic.getTextBeforeCursor(4000, 0)?.length ?: currentFull.length
                }.getOrDefault(currentFull.length)
                val afterLen = runCatching {
                    ic.getTextAfterCursor(4000, 0)?.length ?: 0
                }.getOrDefault(0)
                ic.deleteSurroundingText(beforeLen, afterLen)
                ic.commitText(finalOutput, 1)
            }
            ic.endBatchEdit()
        }

        host.clearAutoLearnBaseline()
        host.performHaptic(strong = true)
        if (finalOutput.isNotEmpty()) {
            onExternalCommitToEngine(finalOutput)
        }
        val undo = ImeLogic.createUndoSnapshot(
            committedText = finalOutput,
            replacedSelection = currentFull
        )
        host.pushUndoSnapshot(undo)
    }

    fun runHelpWriteDraftTransform(preset: HelpWritePromptPreset) {
        val currPhase = host.stateFlow.value.voicePhase
        if (currPhase is VoicePhase.Recording || currPhase is VoicePhase.Processing) return

        host.performKeyFeedback(strong = false)
        toastDismissJob?.cancel()
        activePipelineJob?.cancel()

        activePipelineJob = host.scope.launch {
            val settings = host.repository.settings.value
            val snapshot = host.stateFlow.value
            val isPassword = ImeLogic.isPasswordEditorInputType(snapshot.currentInputType)
            val currentDraft = if (isPassword) "" else host.readFullEditorTextSafely().trim().ifBlank { snapshot.currentEditorText.trim() }
            if (currentDraft.isBlank()) return@launch

            val targetPkg = snapshot.targetPackage
            val targetAppName = snapshot.targetAppName
            val (activeStyle, _) = host.repository.resolveActiveStyle(targetPkg, snapshot.currentInputType)

            host.stateFlow.update {
                it.copy(voicePhase = VoicePhase.Processing(stageText = "正在${preset.label}..."))
            }

            val transformResult = host.aiEngine.runTextTransform(
                settings = settings,
                activeStyle = activeStyle,
                rawOrSelectedText = currentDraft,
                explicitInstruction = preset.instruction,
                targetAppName = targetAppName,
                chatContextMessages = emptyList(),
                chatContextScreenshotBase64 = ""
            )

            transformResult.fold(
                onSuccess = { exec ->
                    recordTokenUsageIfAllowed(
                        usage = exec.tokenUsage,
                        modelName = exec.modelName,
                        featureKey = TokenFeatureKeys.HELP_ME_WRITE,
                        settings = settings
                    )
                    val finalOutput = exec.finalOutput
                    replaceFullEditorTextSafely(finalOutput = finalOutput, originalText = currentDraft)
                    host.stateFlow.update {
                        it.copy(
                            voicePhase = VoicePhase.SuccessToast(
                                preview = ImeLogic.formatSelectionPreview(finalOutput, 24),
                                latencyMs = exec.latencyMs
                            ),
                            tabMode = KeyboardTabMode.QWERTY,
                            voiceSubPanel = VoiceSubPanel.NONE,
                            currentEditorText = finalOutput,
                            selectedHelpWritePreset = null,
                            undoSnapshot = host.peekTopUndoSnapshot(),
                            rawSelectedText = "",
                            ignoreSelectionForThisTurn = false,
                            liveWriteStatus = LiveWriteUiStatus.INACTIVE
                        )
                    }
                    scheduleToastReset()
                    host.showQuickActionToast(
                        AppStrings.pick(
                            host.repository.settings.value.appLanguage,
                            "✓ 已一键成稿 · 可点 ↶ 撤回",
                            "✓ Draft inserted · Tap ↶ to undo",
                            "✓ 已一鍵成稿 · 可點 ↶ 復原"
                        )
                    )
                },
                onFailure = { err ->
                    if (err is CancellationException) return@launch
                    host.performHaptic(strong = true)
                    val errorPhase = ImeLogic.classifyErrorFlags(
                        errorMessage = err.message ?: AppStrings.pick(
                            host.repository.settings.value.appLanguage,
                            "生成失败，请检查网络或 API 配置",
                            "Generation failed — check network or API settings",
                            "產生失敗，請檢查網路或 API 設定"
                        ),
                        hasCachedAudio = false,
                        hasMicPermission = true
                    )
                    host.stateFlow.update { it.copy(voicePhase = errorPhase) }
                }
            )
        }
    }

    private var askAiJob: Job? = null

    fun openAskAiCardPanel() {
        host.performKeyFeedback(strong = false)
        cancelFlypy14VoiceIfActive()
        onResetComposing()
        val stateSnap = host.stateFlow.value
        val isPassword = ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType)
        val fullText = if (isPassword) "" else host.readFullEditorTextSafely().trim().ifBlank { stateSnap.currentEditorText.trim() }
        if (fullText.isBlank()) return

        val isContinuing = stateSnap.askAiFollowUpArmed && stateSnap.askAiHistory.isNotEmpty()
        val completedTurns = if (isContinuing) {
            stateSnap.askAiHistory.filter { it.answer.isNotBlank() && !it.isLoading }
        } else {
            emptyList()
        }
        val priorPairs = completedTurns.map { it.query to it.answer }
        val newTurn = AskAiTurn(query = fullText, isLoading = true)

        host.stateFlow.update {
            it.copy(
                tabMode = KeyboardTabMode.VOICE,
                voiceSubPanel = VoiceSubPanel.ASK_AI_CARD,
                activeIntentMode = VoiceIntentMode.DICTATE,
                askAiQuery = fullText,
                askAiAnswer = "",
                isAskAiLoading = true,
                askAiErrorMessage = null,
                askAiHistory = completedTurns + newTurn,
                askAiFollowUpArmed = false,
                isClipboardOpen = false,
                isToolPanelOpen = false,
                selectedHelpWritePreset = null
            )
        }
        triggerAskAiInference(query = fullText, conversationHistory = priorPairs)
    }

    fun triggerAskAiInference(
        query: String,
        conversationHistory: List<Pair<String, String>> = emptyList()
    ) {
        askAiJob?.cancel()
        askAiJob = host.scope.launch {
            val settings = host.repository.settings.value
            val snapshot = host.stateFlow.value
            val result = host.aiEngine.runAskAiCardQuery(
                settings = settings,
                query = query,
                targetAppName = snapshot.targetAppName,
                conversationHistory = conversationHistory
            )
            result.fold(
                onSuccess = { exec ->
                    recordTokenUsageIfAllowed(
                        usage = exec.tokenUsage,
                        modelName = exec.modelName,
                        featureKey = TokenFeatureKeys.ASK_AI,
                        settings = settings
                    )
                    host.stateFlow.update { prev ->
                        val updatedTurns = if (prev.askAiHistory.isNotEmpty()) {
                            prev.askAiHistory.dropLast(1) + prev.askAiHistory.last().copy(
                                answer = exec.finalOutput,
                                isLoading = false,
                                errorMessage = null
                            )
                        } else {
                            listOf(
                                AskAiTurn(
                                    query = query,
                                    answer = exec.finalOutput,
                                    isLoading = false,
                                    errorMessage = null
                                )
                            )
                        }
                        prev.copy(
                            isAskAiLoading = false,
                            askAiAnswer = exec.finalOutput,
                            askAiErrorMessage = null,
                            askAiHistory = updatedTurns
                        )
                    }
                },
                onFailure = { err ->
                    if (err is CancellationException) return@launch
                    val errMsg = err.message ?: AppStrings.pick(
                        settings.appLanguage,
                        "解答失败，请检查网络或 API 配置",
                        "Failed to answer — check network or API settings",
                        "解答失敗，請檢查網路或 API 設定"
                    )
                    host.stateFlow.update { prev ->
                        val updatedTurns = if (prev.askAiHistory.isNotEmpty()) {
                            prev.askAiHistory.dropLast(1) + prev.askAiHistory.last().copy(
                                isLoading = false,
                                errorMessage = errMsg
                            )
                        } else {
                            prev.askAiHistory
                        }
                        prev.copy(
                            isAskAiLoading = false,
                            askAiErrorMessage = errMsg,
                            askAiHistory = updatedTurns
                        )
                    }
                }
            )
        }
    }

    fun retryAskAiCard() {
        val stateSnap = host.stateFlow.value
        val q = stateSnap.askAiQuery
        if (q.isBlank()) return
        host.performKeyFeedback(strong = false)
        val priorPairs = if (stateSnap.askAiHistory.size > 1) {
            stateSnap.askAiHistory.dropLast(1)
                .filter { it.answer.isNotBlank() && !it.isLoading }
                .map { it.query to it.answer }
        } else {
            emptyList()
        }
        host.stateFlow.update { prev ->
            val updatedTurns = if (prev.askAiHistory.isNotEmpty()) {
                prev.askAiHistory.dropLast(1) + prev.askAiHistory.last().copy(
                    isLoading = true,
                    errorMessage = null
                )
            } else {
                listOf(AskAiTurn(query = q, isLoading = true))
            }
            prev.copy(
                isAskAiLoading = true,
                askAiErrorMessage = null,
                askAiHistory = updatedTurns
            )
        }
        triggerAskAiInference(query = q, conversationHistory = priorPairs)
    }

    fun startAskAiFollowUp() {
        host.performKeyFeedback(strong = false)
        askAiJob?.cancel()
        val stateSnap = host.stateFlow.value
        val completedTurns = stateSnap.askAiHistory.filter { it.answer.isNotBlank() && !it.isLoading }.ifEmpty {
            if (stateSnap.askAiQuery.isNotBlank() && stateSnap.askAiAnswer.isNotBlank()) {
                listOf(AskAiTurn(query = stateSnap.askAiQuery, answer = stateSnap.askAiAnswer))
            } else {
                emptyList()
            }
        }
        val originalText = stateSnap.currentEditorText.ifBlank { stateSnap.askAiQuery }
        if (originalText.isNotBlank()) {
            replaceFullEditorTextSafely(finalOutput = "", originalText = originalText)
        }
        host.stateFlow.update {
            it.copy(
                tabMode = KeyboardTabMode.QWERTY,
                voiceSubPanel = VoiceSubPanel.NONE,
                currentEditorText = "",
                undoSnapshot = host.peekTopUndoSnapshot(),
                isAskAiLoading = false,
                askAiErrorMessage = null,
                askAiHistory = completedTurns,
                askAiFollowUpArmed = completedTurns.isNotEmpty()
            )
        }
        host.showQuickActionToast(
            AppStrings.pick(
                host.repository.settings.value.appLanguage,
                "已保留上下文，打字后点「追问」继续",
                "Context kept · Type and tap Follow up",
                "已保留上下文，打字後點「追問」繼續"
            )
        )
    }

    fun sendAskAiQuickFollowUp(prompt: String) {
        val cleanPrompt = prompt.trim()
        val stateSnap = host.stateFlow.value
        if (cleanPrompt.isBlank() || stateSnap.isAskAiLoading) return
        host.performKeyFeedback(strong = false)
        val existingTurns = stateSnap.askAiHistory.filter { it.answer.isNotBlank() && !it.isLoading }.ifEmpty {
            if (stateSnap.askAiQuery.isNotBlank() && stateSnap.askAiAnswer.isNotBlank()) {
                listOf(AskAiTurn(query = stateSnap.askAiQuery, answer = stateSnap.askAiAnswer))
            } else {
                emptyList()
            }
        }
        val priorPairs = existingTurns.map { it.query to it.answer }
        val newTurn = AskAiTurn(query = cleanPrompt, isLoading = true)
        host.stateFlow.update {
            it.copy(
                tabMode = KeyboardTabMode.VOICE,
                voiceSubPanel = VoiceSubPanel.ASK_AI_CARD,
                askAiQuery = cleanPrompt,
                askAiAnswer = "",
                isAskAiLoading = true,
                askAiErrorMessage = null,
                askAiHistory = existingTurns + newTurn,
                askAiFollowUpArmed = false
            )
        }
        triggerAskAiInference(query = cleanPrompt, conversationHistory = priorPairs)
    }

    fun resetAskAiConversation() {
        host.performKeyFeedback(strong = false)
        askAiJob?.cancel()
        host.stateFlow.update {
            it.copy(
                tabMode = KeyboardTabMode.QWERTY,
                voiceSubPanel = VoiceSubPanel.NONE,
                askAiQuery = "",
                askAiAnswer = "",
                isAskAiLoading = false,
                askAiErrorMessage = null,
                askAiHistory = emptyList(),
                askAiFollowUpArmed = false
            )
        }
    }

    fun returnFromAskAiToQwerty() {
        host.performKeyFeedback(strong = false)
        askAiJob?.cancel()
        host.stateFlow.update {
            it.copy(
                tabMode = KeyboardTabMode.QWERTY,
                voiceSubPanel = VoiceSubPanel.NONE,
                isAskAiLoading = false,
                askAiErrorMessage = null
            )
        }
    }

    fun dismissAskAiAndClearEditor() {
        host.performKeyFeedback(strong = false)
        askAiJob?.cancel()
        val q = host.stateFlow.value.askAiQuery
        replaceFullEditorTextSafely(finalOutput = "", originalText = q)
        host.stateFlow.update {
            it.copy(
                tabMode = KeyboardTabMode.QWERTY,
                voiceSubPanel = VoiceSubPanel.NONE,
                currentEditorText = "",
                undoSnapshot = host.peekTopUndoSnapshot(),
                isAskAiLoading = false,
                askAiErrorMessage = null,
                askAiHistory = emptyList(),
                askAiFollowUpArmed = false
            )
        }
        host.showQuickActionToast(
            AppStrings.pick(
                host.repository.settings.value.appLanguage,
                "✓ 已清空，可点 ↶ 撤回找回",
                "✓ Cleared · Tap ↶ to undo",
                "✓ 已清空，可點 ↶ 復原找回"
            )
        )
    }

    fun copyAskAiAnswer() {
        val answer = host.stateFlow.value.askAiAnswer
        if (answer.isBlank()) return
        host.performKeyFeedback(strong = false)
        host.copyTextToClipboard(answer)
        host.showQuickActionToast(
            AppStrings.pick(
                host.repository.settings.value.appLanguage,
                "✓ 已复制 AI 解答",
                "✓ Copied AI answer",
                "✓ 已複製 AI 解答"
            )
        )
    }

    fun commitAskAiAnswerToEditor() {
        val answer = host.stateFlow.value.askAiAnswer
        if (answer.isBlank()) return
        host.performKeyFeedback(strong = false)
        askAiJob?.cancel()
        val q = host.stateFlow.value.askAiQuery
        replaceFullEditorTextSafely(finalOutput = answer, originalText = q)
        host.stateFlow.update {
            it.copy(
                tabMode = KeyboardTabMode.QWERTY,
                voiceSubPanel = VoiceSubPanel.NONE,
                currentEditorText = answer,
                undoSnapshot = host.peekTopUndoSnapshot(),
                isAskAiLoading = false,
                askAiErrorMessage = null,
                askAiHistory = emptyList(),
                askAiFollowUpArmed = false
            )
        }
        host.showQuickActionToast(
            AppStrings.pick(
                host.repository.settings.value.appLanguage,
                "✓ 已填入输入框 · 可点 ↶ 撤回",
                "✓ Inserted · Tap ↶ to undo",
                "✓ 已填入輸入框 · 可點 ↶ 復原"
            )
        )
    }

    fun scheduleToastReset() {
        toastDismissJob?.cancel()
        toastDismissJob = host.scope.launch {
            delay(2200L)
            host.stateFlow.update { curr ->
                if (curr.voicePhase is VoicePhase.SuccessToast) {
                    curr.copy(voicePhase = VoicePhase.Idle)
                } else {
                    curr
                }
            }
        }
    }

    fun toggleWhisperMode() {
        host.performKeyFeedback(strong = true)
        val nextWhisper = !host.repository.settings.value.whisperModeEnabled
        host.repository.updateSettings { it.copy(whisperModeEnabled = nextWhisper) }
        val lang = host.repository.settings.value.appLanguage
        host.showQuickActionToast(
            if (nextWhisper) {
                AppStrings.pick(lang, "🤫 已开启轻声耳语高敏收音", "🤫 Whisper high-gain mic ON", "🤫 已開啟輕聲耳語高敏收音")
            } else {
                AppStrings.pick(lang, "🎙️ 已恢复标准收音灵敏度", "🎙️ Standard mic gain restored", "🎙️ 已恢復標準收音靈敏度")
            }
        )
    }

    fun runEqualEqualAskAi(fullEditorText: String, query: String) {
        val currPhase = host.stateFlow.value.voicePhase
        if (currPhase is VoicePhase.Recording || currPhase is VoicePhase.Processing) return

        host.performKeyFeedback(strong = true)
        toastDismissJob?.cancel()
        activePipelineJob?.cancel()

        activePipelineJob = host.scope.launch {
            val settings = host.repository.settings.value
            val isZh = AppStrings.isChinese(settings.appLanguage)
            val snapshot = host.stateFlow.value
            val targetPkg = snapshot.targetPackage
            val targetAppName = snapshot.targetAppName
            val (activeStyle, _) = host.repository.resolveActiveStyle(targetPkg, snapshot.currentInputType)

            host.stateFlow.update {
                it.copy(
                    voicePhase = VoicePhase.Processing(
                        stageText = AppStrings.pick(settings.appLanguage, "🤖 AI 思考解答中...", "🤖 Thinking...", "🤖 AI 思考解答中...")
                    )
                )
            }
            if (snapshot.tabMode != KeyboardTabMode.VOICE) {
                host.showQuickActionToast(
                    AppStrings.pick(
                        settings.appLanguage,
                        "🤖 AI 正在解答「${query.take(10)}」…",
                        "🤖 Answering \"${query.take(16)}\"…",
                        "🤖 AI 正在解答「${query.take(10)}」…"
                    )
                )
            }

            val directAskInstruction = if (isZh) {
                "用户在输入框通过 == 向你直接提问或下达写作指令。请忽略<selected_text>的选中改写语义，直接把<selected_text>当作用户的问题或指令本身，直接输出准确、简洁、立即可发送或使用的结果正文（严禁寒暄、严禁解释前缀、严禁复述问题）。"
            } else {
                "The user typed an inline `==` question or writing command in the input field. Treat <selected_text> directly as the user's question or command, and output ONLY a concise, accurate, ready-to-insert answer or draft in the language of <selected_text> (no greetings, no explanations, do not repeat the prompt)."
            }

            val transformResult = host.aiEngine.runTextTransform(
                settings = settings,
                activeStyle = activeStyle,
                rawOrSelectedText = query,
                explicitInstruction = directAskInstruction,
                targetAppName = targetAppName
            )

            transformResult.fold(
                onSuccess = { exec ->
                    recordTokenUsageIfAllowed(
                        usage = exec.tokenUsage,
                        modelName = exec.modelName,
                        featureKey = TokenFeatureKeys.ASK_AI,
                        settings = settings
                    )
                    val finalOutput = exec.finalOutput
                    val ic = host.currentInputConnection()
                    val currentFull = host.readFullEditorTextSafely().ifEmpty { fullEditorText }
                    if (ic != null) {
                        ic.beginBatchEdit()
                        val extracted = runCatching {
                            ic.getExtractedText(ExtractedTextRequest(), 0)
                        }.getOrNull()
                        if (extracted?.text != null) {
                            ic.setSelection(0, extracted.text.length)
                            ic.commitText(finalOutput, 1)
                        } else {
                            val beforeLen = runCatching {
                                ic.getTextBeforeCursor(4000, 0)?.length ?: currentFull.length
                            }.getOrDefault(currentFull.length)
                            val afterLen = runCatching {
                                ic.getTextAfterCursor(4000, 0)?.length ?: 0
                            }.getOrDefault(0)
                            ic.deleteSurroundingText(beforeLen, afterLen)
                            ic.commitText(finalOutput, 1)
                        }
                        ic.endBatchEdit()
                    }

                    host.clearAutoLearnBaseline()
                    host.performHaptic(strong = true)
                    onExternalCommitToEngine(finalOutput)

                    val undo = ImeLogic.createUndoSnapshot(
                        committedText = finalOutput,
                        replacedSelection = currentFull
                    )
                    host.pushUndoSnapshot(undo)

                    host.stateFlow.update {
                        it.copy(
                            voicePhase = VoicePhase.SuccessToast(
                                preview = ImeLogic.formatSelectionPreview(finalOutput, 24),
                                latencyMs = exec.latencyMs
                            ),
                            undoSnapshot = host.peekTopUndoSnapshot(),
                            rawSelectedText = "",
                            ignoreSelectionForThisTurn = false
                        )
                    }
                    scheduleToastReset()
                    if (host.stateFlow.value.tabMode != KeyboardTabMode.VOICE) {
                        host.showQuickActionToast("✓ AI 已填入答案 · 可点 ↶ 撤回")
                    }

                    val isAskAiIncognito = host.stateFlow.value.isIncognitoMode ||
                        settings.manualIncognitoMode ||
                        ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)
                    if (!isAskAiIncognito) {
                        host.repository.addHistory(
                            HistoryRecord(
                                targetAppName = targetAppName,
                                targetPackage = targetPkg,
                                styleName = activeStyle.name,
                                isSpeakToEdit = false,
                                intentMode = VoiceIntentMode.HELP_ME_WRITE,
                                translateTargetLanguage = "",
                                originalSelectedText = currentFull,
                                rawTranscript = "[== 问 AI] $query",
                                polishedText = finalOutput,
                                durationMs = 0L,
                                latencyMs = exec.latencyMs,
                                modeLabel = exec.modeSummary,
                                audioFilePath = "",
                                executionSource = exec.executionSource.name
                            )
                        )
                    }
                },
                onFailure = { err ->
                    if (err is CancellationException) return@launch
                    host.performHaptic(strong = true)
                    val audioRecorder = runCatching { audioRecorderProvider() }.getOrNull()
                    val errorPhase = ImeLogic.classifyErrorFlags(
                        errorMessage = err.message ?: "AI 回答失败，请检查网络或 API 配置",
                        hasCachedAudio = false,
                        hasMicPermission = audioRecorder?.hasRecordPermission() == true
                    )
                    host.stateFlow.update { it.copy(voicePhase = errorPhase) }
                    if (host.stateFlow.value.tabMode != KeyboardTabMode.VOICE) {
                        host.showQuickActionToast("⚠ ${(err.message ?: "AI 回答失败").take(22)}")
                    }
                }
            )
        }
    }

    fun onSelectionUpdated(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        if (newSelStart >= 0 && newSelEnd >= 0) {
            lastKnownSelectionStart = newSelStart
            lastKnownSelectionEnd = newSelEnd
        }
        val composer = activeComposer ?: return
        if (!composer.isActive) return
        composer.onUpdateSelection(newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        val nextUiStatus = composer.uiStatus
        if (host.stateFlow.value.liveWriteStatus != nextUiStatus) {
            host.stateFlow.update { it.copy(liveWriteStatus = nextUiStatus) }
        }
    }

    fun stopRecordingOnTabSwitchOrWindowHidden() {
        cancelFlypy14VoiceIfActive()
        handsFreeSilenceJob?.cancel()
        handsFreeSilenceJob = null
        activeComposer?.cancelSession(rollbackWrittenText = false)
        activeComposer = null
        if (host.stateFlow.value.voicePhase is VoicePhase.Recording) {
            micPressDownTimeMs = 0L
            abortActiveStreamingSession()
            val recorder = runCatching { audioRecorderProvider() }.getOrNull()
            if (recorder != null) {
                host.scope.launch {
                    recorder.cancelRecording()
                }
            }
        }
        if (host.stateFlow.value.liveWriteStatus != LiveWriteUiStatus.INACTIVE) {
            host.stateFlow.update { it.copy(liveWriteStatus = LiveWriteUiStatus.INACTIVE) }
        }
    }

    fun onDestroy() {
        flypy14VoiceGuard.invalidateAll()
        micPressDownTimeMs = 0L
        handsFreeSilenceJob?.cancel()
        handsFreeSilenceJob = null
        activeComposer?.cancelSession(rollbackWrittenText = false)
        activeComposer = null
        abortActiveStreamingSession()
        host.aiEngine.evictLiveStreamingPrewarm()
        activePipelineJob?.cancel()
        toastDismissJob?.cancel()
    }

    private fun recordTokenUsageIfAllowed(
        usage: TokenUsage?,
        modelName: String,
        featureKey: String,
        settings: AppSettings = host.repository.settings.value
    ) {
        if (usage == null || !usage.hasUsage) return
        val stateSnap = host.stateFlow.value
        val isIncognito = stateSnap.isIncognitoMode ||
            settings.manualIncognitoMode ||
            ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType)
        if (!isIncognito && settings.inputStatsEnabled) {
            host.repository.dailyStatsStore.recordTokenUsage(
                usage = usage,
                modelName = modelName,
                featureKey = featureKey,
                enabled = true,
                incognito = false
            )
        }
    }

    companion object {
        const val HANDS_FREE_SILENCE_AUTO_STOP_MS: Long = 8_000L
        const val HANDS_FREE_SILENCE_AMPLITUDE_THRESHOLD: Float = 0.12f
        internal const val PROTECTED_VOICE_SILENCE_HINT: String = "未检测到清晰语音，已保留候选"
        internal const val PROTECTED_VOICE_FAILED_HINT: String = "语音未完成，已保留候选"

        internal fun formatSuccessToastPreview(finalText: String): String {
            val base = ImeLogic.formatSelectionPreview(finalText, 24)
            if (finalText.length < 80) return base
            val savedMinutes = ((finalText.length / 42.0) * 0.72).coerceAtLeast(0.5)
            val suffix = String.format(java.util.Locale.US, "· 约省 %.1f 分钟", savedMinutes)
            return if (base.isNotEmpty()) "$base $suffix" else suffix
        }

        fun isSilentAmplitudeFrame(
            amplitudes: List<Float>,
            threshold: Float = HANDS_FREE_SILENCE_AMPLITUDE_THRESHOLD
        ): Boolean {
            return (amplitudes.lastOrNull() ?: 0.08f) <= threshold
        }
    }
}

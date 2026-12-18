package com.typefree.ime.ime

import android.text.InputType
import android.view.inputmethod.InputConnection
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.HistoryRetention
import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.EngineResult
import com.typefree.ime.ime.engine.EngineState
import com.typefree.ime.ime.engine.InputEngine
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.predict.AiSentenceCompleter
import com.typefree.ime.ime.predict.PredictionCoordinator
import com.typefree.ime.ime.predict.PredictionStore
import com.typefree.ime.ime.predict.StaticPredictor
import com.typefree.ime.network.AiPipelineEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CandidateStripAndEmailPredictionTest {

    private class FakeSymbolPassThroughEngine : InputEngine {
        private val _state = MutableStateFlow(EngineState())
        override val state: StateFlow<EngineState> = _state

        override fun onKey(key: KeyInput): EngineResult {
            return when (key) {
                is KeyInput.CharKey -> EngineResult.Commit(key.char.toString(), remainComposing = false)
                else -> EngineResult.PassThrough
            }
        }

        override fun select(index: Int): EngineResult = EngineResult.Consumed
        override fun clear() {
            _state.value = EngineState()
        }

        override fun flush(): String = ""
        override fun setIncognitoMode(incognito: Boolean) {}
    }

    private class FakeHost(
        override val scope: CoroutineScope,
        initialState: ImeUiState = ImeUiState(
            tabMode = KeyboardTabMode.QWERTY,
            isFlypyChineseMode = true
        ),
        override val aiEngine: AiPipelineEngine = AiPipelineEngine()
    ) : ImeHostCallbacks {
        override val repository: AppRepository
            get() = throw UnsupportedOperationException("FakeHost uses safeSettings fallback")

        override val stateFlow: MutableStateFlow<ImeUiState> = MutableStateFlow(initialState)
        val committedTexts = mutableListOf<String>()
        var surroundingBuffer: String = ""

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
            committedTexts.add(text)
            surroundingBuffer += text
        }

        override fun pushUndoSnapshot(snapshot: UndoSnapshot?) {}
        override fun peekTopUndoSnapshot(): UndoSnapshot? = null
        override fun recordManualEditTouch() {}
        override fun tryAutoLearnFromRecentEdit() {}
        override fun onDictationCommittedForAutoLearn(fullBufferAfterCommit: String) {}
        override fun clearAutoLearnBaseline() {}
        override fun readSelectedTextSafely(): String = ""
        override fun readSurroundingBeforeCursor(maxChars: Int): String = surroundingBuffer.takeLast(maxChars)
        override fun readFullEditorTextSafely(): String = surroundingBuffer
        override fun readSystemClipboardText(): String = ""
        override fun syncSystemClipboardIfNeeded(allowFreshBanner: Boolean) {}
        override fun archiveWavForHistory(wavFile: File, retention: HistoryRetention): File = wavFile
        override fun getLastRecordingWavFile(): File = File("dummy.wav")
        override fun hasRetryWavFile(): Boolean = false
    }

    @Test
    fun candidateStrip_doesNotRenderTopThreeNumericIndices() {
        val candidatesFile = listOf(
            File("app/src/main/java/com/typefree/ime/ime/candidates/CandidateStrips.kt"),
            File("src/main/java/com/typefree/ime/ime/candidates/CandidateStrips.kt")
        ).first { it.exists() }
        val source = candidatesFile.readText()
        assertFalse(
            "CandidateChipItem must not render 1/2/3 numeric badges for top candidates",
            source.contains("if (index < 3)") || source.contains("text = \"\${index + 1}\"")
        )
    }

    @Test
    fun predictionBar_hidesHelpWritePillToPreserveCandidateWidth() {
        val screenFile = listOf(
            File("app/src/main/java/com/typefree/ime/ime/KeyboardScreen.kt"),
            File("src/main/java/com/typefree/ime/ime/KeyboardScreen.kt")
        ).first { it.exists() }
        val source = screenFile.readText()
        val predBlockStart = source.indexOf("PredictionCandidateBar(")
        assertTrue("KeyboardScreen.kt must call PredictionCandidateBar", predBlockStart >= 0)
        val predBlockEnd = source.indexOf(")", startIndex = source.indexOf("onOpenHelpMeWrite", startIndex = predBlockStart))
        val predBlock = source.substring(predBlockStart, predBlockEnd)
        assertTrue(
            "PredictionCandidateBar must pass showHelpWritePill = false to preserve prediction space",
            predBlock.contains("showHelpWritePill = false")
        )
    }

    @Test
    fun staleToggleCannotReopenSheetAfterClearingComposition() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val host = FakeHost(scope)
            val controller = TypingController(host = host, predictionStore = PredictionStore.inMemory(),
                aiSentenceCompleter = AiSentenceCompleter(scope = scope))
            controller.rimeInputEngine = FakeSymbolPassThroughEngine()
            controller.toggleFlypyCandidateSheet()
            assertFalse(host.stateFlow.value.isFlypyCandidateSheetExpanded)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun typingAtSymbol_inChineseAndEnglishModes_suggestsEmailDomainsAndCommitsCleanly() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val host = FakeHost(
                scope = scope,
                initialState = ImeUiState(
                    tabMode = KeyboardTabMode.QWERTY,
                    isFlypyChineseMode = true
                )
            )
            val controller = TypingController(
                host = host,
                predictionStore = PredictionStore.inMemory(),
                staticPredictor = StaticPredictor(),
                aiSentenceCompleter = AiSentenceCompleter(scope = scope),
                predictionIdleDismissMs = 0L
            ).apply {
                rimeInputEngine = FakeSymbolPassThroughEngine()
                isRimeReady = true
            }

            // 1. Chinese mode via secondary symbol (e.g. swipe-up / symbol pad / T9 symbol bar)
            controller.commitSecondarySymbol("@")
            val cnDomains = host.stateFlow.value.predictionCandidates.map { it.text }
            assertEquals(
                listOf("qq.com", "outlook.com", "gmail.com", "foxmail.com", "163.com", "126.com"),
                cnDomains.take(6)
            )
            assertTrue(host.stateFlow.value.isPredictionBarVisible)
            assertNull(controller.predictionCoordinator.lastCommittedWord)

            // Pressing space must NOT accidentally commit "qq.com"; it inserts space and clears suggestions
            controller.insertSpace()
            assertEquals(listOf("@", " "), host.committedTexts)
            assertTrue(host.stateFlow.value.predictionCandidates.isEmpty())

            // 2. Chinese mode via commitQwertyChar("@") and selecting "outlook.com"
            controller.commitQwertyChar("@")
            assertEquals("qq.com", host.stateFlow.value.predictionCandidates[0].text)
            assertEquals("outlook.com", host.stateFlow.value.predictionCandidates[1].text)
            controller.selectPredictionCandidate(1)
            assertEquals(listOf("@", " ", "@", "outlook.com"), host.committedTexts)
            assertTrue(host.stateFlow.value.predictionCandidates.isEmpty())
            assertEquals(0, controller.predictionStore.totalBigramCount())

            // 3. English mode via commitQwertyChar("@") and commitSecondarySymbol("@")
            host.stateFlow.update { it.copy(isFlypyChineseMode = false) }
            controller.commitQwertyChar("a")
            controller.commitQwertyChar("@")
            val enDomains = host.stateFlow.value.predictionCandidates.map { it.text }
            assertEquals(
                listOf("qq.com", "outlook.com", "gmail.com", "foxmail.com", "163.com", "126.com"),
                enDomains.take(6)
            )
            assertTrue(host.stateFlow.value.isPredictionBarVisible)

            // Selecting "gmail.com" commits directly without trailing space and hides prediction bar
            controller.selectPredictionCandidate(2)
            assertEquals("gmail.com", host.committedTexts.last())
            assertTrue(host.stateFlow.value.predictionCandidates.isEmpty())
            assertFalse(host.stateFlow.value.isPredictionBarVisible)

            // Secondary symbol "@" in English mode also works
            controller.commitSecondarySymbol("@")
            assertEquals("qq.com", host.stateFlow.value.predictionCandidates.first().text)
            assertTrue(host.stateFlow.value.isPredictionBarVisible)

            // Typing a regular English letter dismisses email domain suggestions
            controller.commitQwertyChar("b")
            assertTrue(host.stateFlow.value.predictionCandidates.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun typingAtSymbol_inPasswordFieldOrWithPredictionsDisabled_doesNotSuggestEmailDomains() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val passwordState = MutableStateFlow(
                ImeUiState(
                    tabMode = KeyboardTabMode.QWERTY,
                    isFlypyChineseMode = false,
                    currentInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                )
            )
            val coordinator = PredictionCoordinator(
                scope = scope,
                stateFlow = passwordState,
                settingsProvider = { AppSettings(inputScheme = InputScheme.RIME_PINYIN, predictionEnabled = true) },
                idleDismissMs = 0L
            )
            coordinator.onWordCommitted("@", isComposing = false)
            assertTrue(passwordState.value.predictionCandidates.isEmpty())

            val disabledState = MutableStateFlow(
                ImeUiState(
                    tabMode = KeyboardTabMode.QWERTY,
                    isFlypyChineseMode = true
                )
            )
            val disabledCoordinator = PredictionCoordinator(
                scope = scope,
                stateFlow = disabledState,
                settingsProvider = { AppSettings(inputScheme = InputScheme.RIME_PINYIN, predictionEnabled = false) },
                idleDismissMs = 0L
            )
            disabledCoordinator.onWordCommitted("@", isComposing = false)
            assertTrue(disabledState.value.predictionCandidates.isEmpty())

            // Regular punctuation still clears predictions cleanly
            val normalState = MutableStateFlow(
                ImeUiState(
                    tabMode = KeyboardTabMode.QWERTY,
                    isFlypyChineseMode = true
                )
            )
            val normalCoordinator = PredictionCoordinator(
                scope = scope,
                stateFlow = normalState,
                settingsProvider = { AppSettings(inputScheme = InputScheme.RIME_PINYIN, predictionEnabled = true) },
                idleDismissMs = 0L
            )
            normalCoordinator.onWordCommitted("@", isComposing = false)
            assertTrue(normalState.value.predictionCandidates.isNotEmpty())
            normalCoordinator.onWordCommitted("!", isComposing = false)
            assertTrue(normalState.value.predictionCandidates.isEmpty())
        } finally {
            scope.cancel()
        }
    }
}

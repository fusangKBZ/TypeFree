package com.typefree.ime.ime

import android.view.inputmethod.InputConnection
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.HistoryRetention
import com.typefree.ime.data.InMemoryKeyValueStore
import com.typefree.ime.data.JvmAesGcmCipher
import com.typefree.ime.data.SecretVault
import com.typefree.ime.data.SnippetEntry
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.ime.network.AiPipelineEngine
import com.typefree.rime.RimeBridge
import com.typefree.rime.RimeContextSnapshot
import com.typefree.rime.RimeSessionClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class RimeBridgeNonBlockingTest {

    @Test
    fun interactiveCalls_doNotBlockDuringDeploy_andFlushPendingSchemaAndOptionsAfterDeploy() {
        val bridge = RimeBridge()
        val deployStarted = CountDownLatch(1)
        val releaseDeploy = CountDownLatch(1)
        val appliedSchemas = ArrayList<String>()
        val appliedOptions = ConcurrentHashMap<String, Boolean>()

        bridge.deployHookForTest = { schemaId ->
            deployStarted.countDown()
            assertTrue("Test timed out waiting to release deploy", releaseDeploy.await(5, TimeUnit.SECONDS))
            appliedSchemas.add("deploy:$schemaId")
            true
        }
        bridge.selectSchemaHookForTest = { schemaId ->
            appliedSchemas.add("select:$schemaId")
            true
        }
        bridge.setOptionHookForTest = { opt, value ->
            appliedOptions[opt] = value
        }

        val deployFinished = CountDownLatch(1)
        var deployResult = false
        val worker = thread(name = "test-rime-deploy") {
            deployResult = bridge.deploy("rime_ice")
            deployFinished.countDown()
        }

        assertTrue("Deploy should start promptly", deployStarted.await(2, TimeUnit.SECONDS))
        assertTrue("Bridge should report isDeploying=true while deploying", bridge.isDeploying)

        // Simulate Main Thread / IME calling selectSchema, setOption, getOption, clearComposition while deploy holds nativeLock
        val t0 = System.nanoTime()
        assertFalse(bridge.selectSchema("double_pinyin_flypy_14"))
        bridge.setOption("_incognito", true)
        bridge.setOption("fixed_candidate_order", false)
        assertTrue(bridge.getOption("_incognito"))
        assertFalse(bridge.getOption("fixed_candidate_order"))
        bridge.clearComposition()
        assertFalse(bridge.processKey('a'.code))
        assertTrue(bridge.getContext().candidates.isEmpty())
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        assertTrue(
            "Interactive RimeBridge calls must never block Main Thread during deploy (elapsed=${elapsedMs}ms)",
            elapsedMs < 80L
        )
        // Pending schema/options have not touched hooks yet because deploy still owns nativeLock
        assertTrue(appliedOptions.isEmpty())

        // Release deploy and wait for completion
        releaseDeploy.countDown()
        assertTrue(deployFinished.await(3, TimeUnit.SECONDS))
        worker.join(2000)

        assertTrue(deployResult)
        assertFalse(bridge.isDeploying)
        assertTrue(bridge.isDeployed)
        assertEquals("double_pinyin_flypy_14", bridge.activeSchemaId)
        assertEquals(listOf("deploy:rime_ice", "select:double_pinyin_flypy_14"), appliedSchemas)
        assertEquals(true, appliedOptions["_incognito"])
        assertEquals(false, appliedOptions["fixed_candidate_order"])
    }

    @Test
    fun secondRimeBridgeInstance_sharesProcessNativeLock_andNeverBlocksDuringFirstInstanceDeploy() {
        val primaryBridge = RimeBridge()
        val secondaryBridge = RimeBridge()
        val deployStarted = CountDownLatch(1)
        val releaseDeploy = CountDownLatch(1)
        val secondaryHookCalls = AtomicInteger(0)

        primaryBridge.deployHookForTest = { _ ->
            deployStarted.countDown()
            assertTrue(releaseDeploy.await(5, TimeUnit.SECONDS))
            true
        }
        secondaryBridge.selectSchemaHookForTest = { _ ->
            secondaryHookCalls.incrementAndGet()
            true
        }
        secondaryBridge.setOptionHookForTest = { _, _ ->
            secondaryHookCalls.incrementAndGet()
        }

        val deployFinished = CountDownLatch(1)
        val worker = thread(name = "test-primary-deploy") {
            primaryBridge.deploy("double_pinyin_flypy_14")
            deployFinished.countDown()
        }

        try {
            assertTrue("Primary deploy should start promptly", deployStarted.await(2, TimeUnit.SECONDS))
            assertTrue("Secondary bridge must observe process-wide deploying state", secondaryBridge.isDeploying)

            val t0 = System.nanoTime()
            assertFalse(secondaryBridge.selectSchema("rime_ice"))
            secondaryBridge.setOption("_incognito", true)
            secondaryBridge.clearComposition()
            assertFalse(secondaryBridge.processKey('a'.code))
            assertTrue(secondaryBridge.getContext().candidates.isEmpty())
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

            assertTrue(
                "Secondary RimeBridge must never bypass process-wide tryLock (elapsed=${elapsedMs}ms)",
                elapsedMs < 80L
            )
            assertEquals("Secondary bridge must not invoke native/hooks while primary holds lock", 0, secondaryHookCalls.get())
        } finally {
            releaseDeploy.countDown()
            assertTrue(deployFinished.await(3, TimeUnit.SECONDS))
            worker.join(2000)
        }
    }

    @Test
    fun deployWithCleanup_executesBeforeMaintenanceStrictlyUnderLockBeforeDeployHook() {
        val bridge = RimeBridge()
        val events = ArrayList<String>()

        bridge.deployHookForTest = { schemaId ->
            assertTrue("isDeploying must be true during deploy hook", bridge.isDeploying)
            events.add("deploy:$schemaId")
            true
        }

        val ok = bridge.deployWithCleanup("double_pinyin_flypy_14") {
            assertTrue("isDeploying must already be true during beforeMaintenance cleanup", bridge.isDeploying)
            events.add("cleanup")
        }

        assertTrue(ok)
        assertFalse(bridge.isDeploying)
        assertEquals(listOf("cleanup", "deploy:double_pinyin_flypy_14"), events)
    }

    @Test
    fun typingController_withInjectedRimeEngine_neverTouchesFallbackRimeBridge() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repo = AppRepository(
                appContext = null,
                publicStore = InMemoryKeyValueStore(),
                secretVault = SecretVault(store = InMemoryKeyValueStore(), cipher = JvmAesGcmCipher())
            )
            val state = MutableStateFlow(ImeUiState())
            val host = object : ImeHostCallbacks {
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
                ) {}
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

            val fallbackCalls = AtomicInteger(0)
            val injectedCalls = AtomicInteger(0)

            fun countingClient(counter: AtomicInteger): RimeSessionClient = object : RimeSessionClient {
                override var activeSchemaId: String = "rime_ice"
                override var pageSize: Int = 24
                override val isNativeLoaded: Boolean = false
                override var isDeployed: Boolean = true
                override val wordCount: Int = 100
                override fun initialize(sharedDir: String, userDir: String): Boolean = true
                override fun deploy(schemaId: String): Boolean = true
                override fun selectSchema(schemaId: String): Boolean {
                    counter.incrementAndGet()
                    activeSchemaId = schemaId
                    return true
                }
                override fun processKey(keyCode: Int, mask: Int): Boolean {
                    counter.incrementAndGet()
                    return false
                }
                override fun processKeyText(keys: String): RimeContextSnapshot = RimeContextSnapshot()
                override fun getContext(maxCandidates: Int): RimeContextSnapshot = RimeContextSnapshot()
                override fun selectCandidate(index: Int): String? = null
                override fun commitComposition(): String? = null
                override fun getCommit(): String? = null
                override fun clearComposition() {
                    counter.incrementAndGet()
                }
                override fun setOption(option: String, value: Boolean) {
                    counter.incrementAndGet()
                }
                override fun getOption(option: String): Boolean = false
                override fun syncUserData(): Boolean = true
                override fun getVersion(): String = "fake"
            }

            val fallbackEngine = RimeInputEngine(rimeBridge = countingClient(fallbackCalls))
            val injectedEngine = RimeInputEngine(rimeBridge = countingClient(injectedCalls))
            fallbackCalls.set(0)
            injectedCalls.set(0)

            val controller = TypingController(host = host, defaultRimeEngine = fallbackEngine)
            controller.rimeInputEngine = injectedEngine

            controller.resetComposing()
            controller.setIncognitoMode(true)
            controller.setFixedCandidateOrder(true)
            controller.updateSnippets(
                listOf(SnippetEntry(title = "测试", voiceTriggers = "", flypyCode = ";cs", content = "测试内容", enabled = true))
            )
            controller.recordExternalCommit("已提交")

            assertEquals("Fallback engine must never be touched once rimeInputEngine is injected", 0, fallbackCalls.get())
            assertTrue("Injected engine should receive lifecycle & option calls", injectedCalls.get() > 0)
        } finally {
            scope.cancel()
        }
    }
}

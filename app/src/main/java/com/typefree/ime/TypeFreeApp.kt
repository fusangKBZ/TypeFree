package com.typefree.ime

import android.app.Application
import android.util.Log
import com.typefree.ime.bubble.TypeFreeBubbleController
import com.typefree.ime.data.AppRepository
import com.typefree.ime.ime.engine.CompactEnglishLexicon
import com.typefree.ime.ime.engine.SelectionHistory
import com.typefree.ime.ime.candidates.StrokeIndex
import com.typefree.ime.ime.engine.Flypy14Decoder
import com.typefree.ime.ime.engine.Flypy14Words
import com.typefree.ime.ime.engine.Flypy14SlotCharIndex
import com.typefree.ime.ime.engine.RimeDataManager
import com.typefree.ime.ime.engine.RimeDeploymentState
import com.typefree.ime.ime.engine.RimeInputEngine
import com.typefree.rime.NeuralRerankerBridge
import com.typefree.ime.localai.LocalAiProcessInit
import com.typefree.ime.localai.LocalAiServiceClient
import com.typefree.ime.localai.LocalInferenceEngineBootstrap
import com.typefree.ime.localai.LocalModelRegistry
import com.typefree.ime.localai.ProcessUtil
import com.typefree.ime.network.AiPipelineEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class TypeFreeApp : Application() {

    lateinit var repository: AppRepository
        private set

    lateinit var aiEngine: AiPipelineEngine
        private set

    lateinit var rimeDataManager: RimeDataManager
        private set

    lateinit var rimeInputEngine: RimeInputEngine
        private set

    lateinit var localAiClient: LocalAiServiceClient
        private set

    lateinit var localModelRegistry: LocalModelRegistry
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rimeDeploying = AtomicBoolean(false)
    private val hotwordsRefreshStarted = AtomicBoolean(false)

    fun scheduleLiveHotwordsRefreshIfStale() {
        if (!hotwordsRefreshStarted.compareAndSet(false, true)) return
        appScope.launch {
            runCatching {
                rimeDataManager.refreshLiveHotwordsIfStale()
            }.onSuccess { syncRes ->
                if (syncRes != null) {
                    Log.i("TypeFreeRime", "Background daily hotwords check completed: $syncRes")
                }
            }.onFailure { err ->
                Log.w("TypeFreeRime", "Background daily hotwords check skipped: ${err.message}")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        if (ProcessUtil.isLocalAiProcess(this)) {
            LocalAiProcessInit.init(this)
            return
        }
        LocalInferenceEngineBootstrap.initialize(this)
        repository = AppRepository(this)
        localAiClient = LocalAiServiceClient(this)
        localModelRegistry = LocalModelRegistry(
            context = this,
            localAiClient = localAiClient
        )
        aiEngine = AiPipelineEngine(
            localAiClient = localAiClient,
            localModelRegistry = localModelRegistry
        )
        rimeDataManager = RimeDataManager(this)
        rimeInputEngine = RimeInputEngine(
            rimeBridge = rimeDataManager.rimeBridge,
            initialScheme = repository.settings.value.inputScheme,
            neuralAsyncDispatcher = RimeInputEngine.createDefaultNeuralAsyncDispatcher()
        )
        rimeInputEngine.setFixedCandidateOrder(repository.settings.value.fixedCandidateOrder)
        rimeInputEngine.ensureNeuralReady = {
            if (!Flypy14SlotCharIndex.shared.isLoaded) {
                val slotOk = Flypy14SlotCharIndex.shared.loadFromContextAssets(this@TypeFreeApp)
                Log.i("TypeFreeRime", "Lazy-loaded Flypy14SlotCharIndex: ok=$slotOk")
            }
            if (!NeuralRerankerBridge.isLoaded() && rimeDataManager.installedNeuralModelFile() != null) {
                val modelOk = rimeDataManager.syncNeuralRerankerRuntime()
                Log.i(
                    "TypeFreeRime",
                    "Lazy-loaded NeuralReranker: ok=$modelOk, err='${NeuralRerankerBridge.lastLoadError()}'"
                )
            }
        }
        rimeInputEngine.neuralAvailable = { NeuralRerankerBridge.isLoaded() }
        rimeInputEngine.neuralModelVersion = { NeuralRerankerBridge.modelGeneration }
        val loadFlypy14 = appScope.launch(start = CoroutineStart.LAZY) {
            runCatching {
                val words = assets.open("predict/flypy14_words.tsv").bufferedReader()
                    .useLines { Flypy14Words.load(it) }
                rimeInputEngine.flypy14Decoder = assets.open("predict/flypy14_lm.tsv")
                    .bufferedReader().useLines { Flypy14Decoder.load(it, words) }
            }.onFailure { Log.w("TypeFreeRime", "Flypy14 model unavailable", it) }
        }
        rimeInputEngine.requestFlypy14Decoder = { loadFlypy14.start() }
        appScope.launch {
            runCatching {
                rimeDataManager.refreshPersonalLexiconAsync()
            }
            runCatching { assets.open("predict/strokes.tsv").bufferedReader().useLines(StrokeIndex::load) }
            val sharedEnglish = runCatching {
                CompactEnglishLexicon.loadFromContextAssets(this@TypeFreeApp)
            }.getOrNull()
            runCatching {
                rimeInputEngine.flypy14MixedMatcher.loadFromContextAssets(this@TypeFreeApp, sharedEnglish)
            }
            runCatching {
                rimeInputEngine.t9MixedMatcher.loadFromContextAssets(this@TypeFreeApp, sharedEnglish)
            }
            runCatching {
                val slotOk = Flypy14SlotCharIndex.shared.loadFromContextAssets(this@TypeFreeApp)
                Log.i("TypeFreeRime", "Startup Flypy14SlotCharIndex ready=$slotOk")
            }
            runCatching {
                val modelOk = rimeDataManager.syncNeuralRerankerRuntime()
                Log.i(
                    "TypeFreeRime",
                    "Startup NeuralReranker ready=$modelOk, err='${NeuralRerankerBridge.lastLoadError()}'"
                )
            }
        }
        TypeFreeBubbleController.syncBubbleService(this)
        ensureRimeDeployed()
    }

    fun ensureRimeDeployed() {
        if (rimeDataManager.isReady) return
        if (!rimeDeploying.compareAndSet(false, true)) return
        appScope.launch {
            try {
                if (rimeInputEngine.selectionHistory == null) {
                    rimeInputEngine.selectionHistory = SelectionHistory.open(noBackupFilesDir, appScope)
                }
                val initialScheme = repository.settings.value.inputScheme
                val state = rimeDataManager.deployDefaultSync(initialScheme)
                val latestScheme = repository.settings.value.inputScheme
                rimeInputEngine.setInputScheme(latestScheme)
                rimeInputEngine.setFixedCandidateOrder(repository.settings.value.fixedCandidateOrder)
                if (state is RimeDeploymentState.Ready) {
                    Log.i(
                        "TypeFreeRime",
                        "librime(${rimeDataManager.rimeBridge.getVersion()}) deployed in background: words=${state.wordCount}, schema=${state.activeSchemaId}, full=${state.hasFullRimeIce}, durationMs=${state.deployDurationMs}"
                    )
                    scheduleLiveHotwordsRefreshIfStale()
                }
            } catch (e: Exception) {
                Log.e("TypeFreeRime", "Failed to deploy Rime in background", e)
            } finally {
                rimeDeploying.set(false)
            }
        }
    }

    companion object {
        lateinit var instance: TypeFreeApp
            private set
    }
}

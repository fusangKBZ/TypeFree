package com.typefree.ime.bench

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.typefree.ime.TypeFreeApp
import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.engine.CandidateContextReranker
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.predict.PredictionStore
import com.typefree.ime.ime.predict.StaticPredictor
import java.io.File

/** Runs the production engine against a disposable, freshly installed emulator profile. */
class Flypy14Benchmark : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        waitForIdleSync()
        val app = targetContext.applicationContext as TypeFreeApp
        val engine = app.rimeInputEngine
        val predictor = StaticPredictor().apply { loadBundledAssetsIfAvailable(app) }
        val deadline = System.currentTimeMillis() + 120000
        while (engine.flypy14Decoder == null || !app.rimeDataManager.isReady || !engine.flypy14SlotCharIndex.isLoaded) {
            check(System.currentTimeMillis() < deadline) { "Deployment timeout" }
            Thread.sleep(100)
        }
        engine.flypy14SlotCharIndex.loadFromContextAssets(app)
        engine.setInputScheme(InputScheme.RIME_DOUBLE_PINYIN_FLYPY_14)
        check(engine.rimeBridge.activeSchemaId == "double_pinyin_flypy_14")
        engine.contextMatchScorer = CandidateContextReranker.defaultScorer(PredictionStore.inMemory(), predictor)
        val cases = File(app.filesDir, "bench14.tsv").readLines()
        val output = File(app.filesDir, "out14.tsv")
        output.bufferedWriter().use { out ->
            for ((n, line) in (cases.take(20) + cases).withIndex()) {
                val (id, code, context) = line.split('\t')
                engine.clear()
                engine.surroundingContextProvider = { context }
                engine.contextPrevWordsProvider = { predictor.resolveSemanticTailPair(context) }
                val elapsed = code.map { token ->
                    val start = System.nanoTime()
                    engine.onKey(KeyInput.CharKey(token))
                    (System.nanoTime() - start) / 1000
                }
                engine.freezeCandidates()
                if (n < 20) continue
                val words = engine.state.value.candidates.take(10).joinToString(" ") { it.text }
                out.appendLine(listOf(id, elapsed.joinToString(","), words).joinToString("\t"))
                if (n % 20 == 0) out.flush()
            }
        }
        engine.clear()
        finish(Activity.RESULT_OK, Bundle().apply { putInt("count", cases.size) })
    }
}

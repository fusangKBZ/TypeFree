package com.typefree.ime.ime.engine

import com.typefree.rime.NeuralBeamCandidate
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Monotonic millisecond clock abstraction for deterministic adaptive inference testing.
 */
fun interface Flypy14AdaptiveClock {
    fun nowMs(): Long

    companion object {
        val SYSTEM_MONOTONIC: Flypy14AdaptiveClock = Flypy14AdaptiveClock {
            System.nanoTime() / 1_000_000L
        }
    }
}

/**
 * Handle for cancelling a scheduled delayed refinement task without blocking any thread.
 */
fun interface Flypy14ScheduledTask {
    fun cancel()
}

/**
 * Non-blocking delayed scheduler abstraction for adaptive 14-key coalescing.
 * Never sleeps on the UI thread or the shared neural inference worker thread.
 */
fun interface Flypy14AdaptiveScheduler {
    fun schedule(delayMs: Long, action: Runnable): Flypy14ScheduledTask

    companion object {
        fun createDaemonScheduler(
            threadName: String = "TypeNeo-AdaptiveCoalesce"
        ): Flypy14AdaptiveScheduler {
            val executor = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, threadName).apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
                }
            }
            return Flypy14AdaptiveScheduler { delayMs, action ->
                val future = executor.schedule(
                    action,
                    delayMs.coerceAtLeast(0L),
                    TimeUnit.MILLISECONDS
                )
                Flypy14ScheduledTask { future.cancel(false) }
            }
        }
    }
}

/**
 * Recognizable production async dispatcher pairing the dedicated single-thread neural
 * worker with a lazily initialized daemon timer for adaptive 14-key coalescing.
 *
 * Manual test queue lambdas (`(Runnable) -> Unit`) are not instances of this type, so
 * test queues preserve immediate execution unless an adaptive scheduler is explicitly set.
 */
internal class ProductionNeuralAsyncDispatcher(
    private val worker: ExecutorService,
    schedulerProvider: () -> Flypy14AdaptiveScheduler = {
        Flypy14AdaptiveScheduler.createDaemonScheduler()
    }
) : (Runnable) -> Unit {

    internal val adaptiveScheduler: Flypy14AdaptiveScheduler by lazy(schedulerProvider)

    override fun invoke(task: Runnable) {
        worker.execute(task)
    }
}

/**
 * In-memory adaptive coalescing policy for 14-key Xiaohe Shuangpin full-sentence async neural
 * refinement.
 *
 * Uses only monotonic keystroke intervals and a bounded rolling average of recent actual neural
 * inference durations (never persists input or text) to briefly coalesce intermediate inferences
 * during rapid bursts, while running full-quality refinement immediately after pauses and never
 * delaying 1-char, 2-char, or non-14-key schemes.
 */
internal class Flypy14AdaptiveInference(
    val clock: Flypy14AdaptiveClock = Flypy14AdaptiveClock.SYSTEM_MONOTONIC,
    val config: Config = Config()
) {

    data class Config(
        val minSyllables: Int = MIN_ADAPTIVE_SYLLABLES,
        val longSentenceSyllables: Int = LONG_SENTENCE_SYLLABLES,
        val latencyWindowSize: Int = DEFAULT_LATENCY_WINDOW_SIZE,
        val defaultLatencyEstimateMs: Long = DEFAULT_LATENCY_ESTIMATE_MS,
        val minLatencyToCoalesceMs: Long = MIN_LATENCY_TO_COALESCE_MS,
        val maxLatencySampleMs: Long = MAX_LATENCY_SAMPLE_MS,
        val minFastBurstIntervalMs: Long = MIN_FAST_BURST_INTERVAL_MS,
        val maxFastBurstIntervalMs: Long = MAX_FAST_BURST_INTERVAL_MS,
        val minCoalesceDelayMs: Long = MIN_COALESCE_DELAY_MS,
        val maxCoalesceDelayMs: Long = MAX_COALESCE_DELAY_MS,
        val longSentenceMaxCoalesceDelayMs: Long = LONG_SENTENCE_MAX_COALESCE_DELAY_MS
    ) {
        init {
            require(minSyllables >= 3) { "1-char and 2-char inputs must never be delayed" }
            require(latencyWindowSize >= 1) { "latencyWindowSize must be positive" }
            require(maxLatencySampleMs >= 0L) { "maxLatencySampleMs must be non-negative" }
        }
    }

    data class Decision(
        val coalesceDelayMs: Long,
        val keyIntervalMs: Long?,
        val averageLatencyMs: Long,
        val latencySampleCount: Int
    ) {
        val shouldCoalesce: Boolean
            get() = coalesceDelayMs > 0L
    }

    private val lock = Any()
    private val latencySamples = LongArray(config.latencyWindowSize)
    private var latencyCursor: Int = 0
    private var latencyCount: Int = 0
    private var latencySum: Long = 0L

    private var lastKeystrokeAtMs: Long? = null
    private var lastKeyIntervalMs: Long? = null

    /**
     * Records a 14-key composing keystroke timestamp and returns the interval since the previous
     * keystroke in the current burst (or `null` for the first keystroke after a reset).
     */
    fun recordKeystroke(): Long? {
        val now = clock.nowMs()
        synchronized(lock) {
            val prev = lastKeystrokeAtMs
            val interval = if (prev != null) (now - prev).coerceAtLeast(0L) else null
            lastKeystrokeAtMs = now
            lastKeyIntervalMs = interval
            return interval
        }
    }

    /**
     * Records an actual completed 14-key full-sentence neural inference duration into the
     * in-memory rolling window.
     */
    fun recordInferenceLatency(elapsedMs: Long) {
        val clamped = elapsedMs.coerceIn(0L, config.maxLatencySampleMs)
        synchronized(lock) {
            if (latencyCount < latencySamples.size) {
                latencySamples[latencyCursor] = clamped
                latencySum += clamped
                latencyCount++
            } else {
                latencySum -= latencySamples[latencyCursor]
                latencySamples[latencyCursor] = clamped
                latencySum += clamped
            }
            latencyCursor = (latencyCursor + 1) % latencySamples.size
        }
    }

    fun averageInferenceLatencyMs(): Long = synchronized(lock) {
        averageLatencyLocked()
    }

    fun latencySampleCount(): Int = synchronized(lock) {
        latencyCount
    }

    /**
     * Resets burst cadence tracking (e.g. on clear, backspace, freeze, commit, or mode switch)
     * while preserving device inference latency calibration.
     */
    fun resetKeystrokeCadence() {
        synchronized(lock) {
            lastKeystrokeAtMs = null
            lastKeyIntervalMs = null
        }
    }

    /**
     * Resets both keystroke cadence and latency history (e.g. when the neural model changes).
     */
    fun resetAll() {
        synchronized(lock) {
            lastKeystrokeAtMs = null
            lastKeyIntervalMs = null
            latencySamples.fill(0L)
            latencyCursor = 0
            latencyCount = 0
            latencySum = 0L
        }
    }

    /**
     * Computes whether the current 14-key full-sentence async refinement should be briefly
     * coalesced (`coalesceDelayMs > 0`) or dispatched immediately (`coalesceDelayMs == 0`).
     */
    fun decide(syllableCount: Int, fromKeystroke: Boolean = true): Decision {
        val interval: Long?
        val avgLatency: Long
        val samples: Int
        synchronized(lock) {
            interval = lastKeyIntervalMs
            avgLatency = averageLatencyLocked()
            samples = latencyCount
        }
        if (!fromKeystroke || syllableCount < config.minSyllables) {
            return Decision(0L, interval, avgLatency, samples)
        }
        if (interval == null || avgLatency < config.minLatencyToCoalesceMs) {
            return Decision(0L, interval, avgLatency, samples)
        }
        val burstLimitMs = (avgLatency * 4L).coerceIn(
            config.minFastBurstIntervalMs,
            config.maxFastBurstIntervalMs
        )
        if (interval > burstLimitMs) {
            return Decision(0L, interval, avgLatency, samples)
        }
        val maxDelay = if (syllableCount >= config.longSentenceSyllables) {
            config.longSentenceMaxCoalesceDelayMs
        } else {
            config.maxCoalesceDelayMs
        }
        if (interval >= maxDelay) {
            return Decision(0L, interval, avgLatency, samples)
        }
        val minDelay = config.minCoalesceDelayMs.coerceAtMost(maxDelay)
        val targetByInterval = interval + INTERVAL_LEAD_MARGIN_MS
        val targetByLatency = (avgLatency * 3L) / 2L
        val delayMs = maxOf(targetByInterval, targetByLatency).coerceIn(minDelay, maxDelay)
        return Decision(delayMs, interval, avgLatency, samples)
    }

    private fun averageLatencyLocked(): Long {
        if (latencyCount == 0) return config.defaultLatencyEstimateMs
        return latencySum / latencyCount
    }

    companion object {
        const val MIN_ADAPTIVE_SYLLABLES: Int = 3
        const val LONG_SENTENCE_SYLLABLES: Int = 6
        const val DEFAULT_LATENCY_WINDOW_SIZE: Int = 8
        const val DEFAULT_LATENCY_ESTIMATE_MS: Long = 24L
        const val MIN_LATENCY_TO_COALESCE_MS: Long = 12L
        const val MAX_LATENCY_SAMPLE_MS: Long = 500L
        const val MIN_FAST_BURST_INTERVAL_MS: Long = 80L
        const val MAX_FAST_BURST_INTERVAL_MS: Long = 160L
        const val MIN_COALESCE_DELAY_MS: Long = 24L
        const val MAX_COALESCE_DELAY_MS: Long = 120L
        const val LONG_SENTENCE_MAX_COALESCE_DELAY_MS: Long = 100L
        private const val INTERVAL_LEAD_MARGIN_MS: Long = 16L
    }
}

/**
 * Single-inference scoped cache for [NeuralSentenceScorer.scoreSentencesExact].
 *
 * Lives only for the duration of one 14-key inference pass so [CandidateContextReranker.rerank]
 * and [Flypy14CandidateFusion.merge] share valid finite exact scores for identical
 * `(precedingContext, sentence)` pairs without recomputation, while aborting immediately when
 * the async generation has been invalidated.
 */
internal class Flypy14ScopedExactScoreCache(
    private val delegate: NeuralSentenceScorer,
    private val isStillValid: () -> Boolean = { true }
) : NeuralSentenceScorer {

    private data class CacheKey(
        val precedingContext: String,
        val sentence: String
    )

    private val validScores = HashMap<CacheKey, Float>(16)

    override fun scoreSentences(
        precedingContext: String,
        sentences: List<String>
    ): FloatArray {
        if (!isStillValid() || sentences.isEmpty()) return FloatArray(0)
        return delegate.scoreSentences(precedingContext, sentences)
    }

    override fun scoreSentencesExact(
        precedingContext: String,
        sentences: List<String>
    ): FloatArray {
        if (!isStillValid() || sentences.isEmpty()) return FloatArray(0)
        val missing = ArrayList<String>(sentences.size)
        val missingPos = HashMap<String, Int>(sentences.size * 2)
        for (sentence in sentences) {
            val key = CacheKey(precedingContext, sentence)
            if (!validScores.containsKey(key) && !missingPos.containsKey(sentence)) {
                missingPos[sentence] = missing.size
                missing.add(sentence)
            }
        }
        var freshScores: FloatArray? = null
        if (missing.isNotEmpty()) {
            if (!isStillValid()) return FloatArray(0)
            val scored = delegate.scoreSentencesExact(precedingContext, missing)
            if (scored.size != missing.size) return FloatArray(0)
            freshScores = scored
            for (i in missing.indices) {
                val value = scored[i]
                if (value.isFinite()) {
                    validScores[CacheKey(precedingContext, missing[i])] = value
                }
            }
        }
        return FloatArray(sentences.size) { i ->
            val sentence = sentences[i]
            val cached = validScores[CacheKey(precedingContext, sentence)]
            if (cached != null) {
                cached
            } else {
                val pos = missingPos[sentence]
                if (freshScores != null && pos != null) freshScores[pos] else Float.NaN
            }
        }
    }
}

/**
 * Single-inference cancellation guard for [NeuralBeamDecoder] so stale async passes skip
 * expensive beam decoding immediately without modifying the underlying decoder implementation.
 */
internal class Flypy14CancellableBeamDecoder(
    private val delegate: NeuralBeamDecoder,
    private val isStillValid: () -> Boolean
) : NeuralBeamDecoder {

    override fun decodeSlots(
        precedingContext: String,
        slotCharLists: List<String>
    ): List<NeuralBeamCandidate> {
        if (!isStillValid()) return emptyList()
        return delegate.decodeSlots(precedingContext, slotCharLists)
    }

    override fun decodeSlotsWithPriors(
        precedingContext: String,
        slotCharLists: List<String>,
        slotPriors: List<FloatArray>?
    ): List<NeuralBeamCandidate> {
        if (!isStillValid()) return emptyList()
        return delegate.decodeSlotsWithPriors(precedingContext, slotCharLists, slotPriors)
    }

    override fun decodeSlotsWithPriorsAndBridges(
        precedingContext: String,
        slotCharLists: List<String>,
        slotPriors: List<FloatArray>?,
        bridgeWords: List<String>?
    ): List<NeuralBeamCandidate> {
        if (!isStillValid()) return emptyList()
        return delegate.decodeSlotsWithPriorsAndBridges(
            precedingContext,
            slotCharLists,
            slotPriors,
            bridgeWords
        )
    }
}

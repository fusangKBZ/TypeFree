package com.typefree.ime.ime.v2

import android.content.Context
import com.typefree.ime.localai.DeviceRamTierResolver
import com.typefree.ime.localai.LocalAiServiceClient
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Backend abstraction over [LocalAiServiceClient] so [L2ArbiterCoordinator] can be unit-tested
 * deterministically without Android Binder.
 */
interface L2ScoreBackend {
    val isReady: Boolean
    suspend fun scoreCandidatesBatch(
        prefixContext: String,
        candidates: Array<String>,
        timeoutMs: Int,
        requestId: Long
    ): FloatArray

    fun cancelScoreRequest(requestId: Long)
}

data class ArbitrationMergeResult<T>(
    val candidates: List<T>,
    val promotedToSlot0: Boolean,
    val insertedAtSlot1: Boolean,
    val winnerOriginalIndex: Int
)

/**
 * Coordinates asynchronous Qwen3.5-0.8B L2 Deep Semantic Arbitration (ADR-006 & ADR-009).
 *
 * Trigger gates:
 * - Enabled AND not incognito AND not password field
 * - User has NOT touched the candidate strip (`!touched`)
 * - Device thermal headroom and available RAM are healthy (`thermalOk && ramOk`)
 * - Sentence length >= 4 syllables (`syllableCount >= 4`)
 * - High ambiguity (`top1Score - top2Score < 0.8f`)
 *
 * WYSIWYG merge guarantees (ADR-009):
 * - Once Frame 1 is painted (`slot0Pinned == true`), NEVER steals visible slot 0; places a strong
 *   L2 winner cleanly into slot 1.
 * - Only when `!slot0Pinned && !touched` and L2 has an overwhelming confidence margin may it
 *   optionally promote the winner to slot 0.
 */
class L2ArbiterCoordinator(
    private val backend: L2ScoreBackend,
    private val enabledProvider: () -> Boolean = { true },
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    constructor(
        client: LocalAiServiceClient,
        enabledProvider: () -> Boolean = { true },
        clockMs: () -> Long = System::currentTimeMillis
    ) : this(
        backend = object : L2ScoreBackend {
            override val isReady: Boolean
                get() = client.isServiceAlive.value

            override suspend fun scoreCandidatesBatch(
                prefixContext: String,
                candidates: Array<String>,
                timeoutMs: Int,
                requestId: Long
            ): FloatArray = client.scoreCandidatesBatch(
                prefixContext = prefixContext,
                candidates = candidates,
                timeoutMs = timeoutMs,
                requestId = requestId
            )

            override fun cancelScoreRequest(requestId: Long) {
                client.cancelScoreRequest(requestId)
            }
        },
        enabledProvider = enabledProvider,
        clockMs = clockMs
    )

    private val requestIdGen = AtomicLong(1L)
    private val activeRequestId = AtomicLong(0L)

    fun nextRequestId(): Long = requestIdGen.getAndIncrement()

    /**
     * Evaluates whether an asynchronous L2 batch scoring request should be fired.
     *
     * Matches pinned Wave 2 contract:
     * `shouldTrigger(syllableCount, top1Score, top2Score, touched, incognito, thermalOk)`
     */
    fun shouldTrigger(
        syllableCount: Int,
        top1Score: Float,
        top2Score: Float,
        touched: Boolean,
        incognito: Boolean,
        thermalOk: Boolean,
        ramOk: Boolean = true,
        passwordField: Boolean = false
    ): Boolean {
        if (!enabledProvider()) return false
        if (incognito || passwordField) return false
        if (touched) return false
        if (!thermalOk || !ramOk) return false
        if (!backend.isReady) return false
        if (syllableCount < MIN_SYLLABLES_FOR_L2) return false
        if (!top1Score.isFinite() || !top2Score.isFinite()) return false
        val margin = top1Score - top2Score
        return margin < AMBIGUITY_MARGIN_THRESHOLD
    }

    /**
     * Fires zero-batching shared-prefix scoring on `:local_ai` for up to 6 candidates, cancelling
     * any superseded in-flight arbitration request first.
     *
     * Matches pinned Wave 2 contract:
     * `suspend fun arbitrate(prefixCtx, candidates, timeoutMs, requestId): FloatArray`
     */
    suspend fun arbitrate(
        prefixCtx: String,
        candidates: List<String>,
        timeoutMs: Int = DEFAULT_ARBITRATE_TIMEOUT_MS,
        requestId: Long = nextRequestId(),
        incognito: Boolean = false,
        passwordField: Boolean = false
    ): FloatArray {
        if (!enabledProvider() || incognito || passwordField || !backend.isReady) {
            return FloatArray(0)
        }
        if (candidates.size < 2 || timeoutMs <= 0) {
            return FloatArray(0)
        }

        val cappedCount = min(candidates.size, MAX_ARBITRATE_CANDIDATES)
        val batch = Array(cappedCount) { idx -> candidates[idx] }
        return arbitrate(
            prefixCtx = prefixCtx,
            candidates = batch,
            timeoutMs = timeoutMs,
            requestId = requestId,
            incognito = incognito,
            passwordField = passwordField
        )
    }

    suspend fun arbitrate(
        prefixCtx: String,
        candidates: Array<String>,
        timeoutMs: Int = DEFAULT_ARBITRATE_TIMEOUT_MS,
        requestId: Long = nextRequestId(),
        incognito: Boolean = false,
        passwordField: Boolean = false
    ): FloatArray {
        if (!enabledProvider() || incognito || passwordField || !backend.isReady) {
            return FloatArray(0)
        }
        if (candidates.size < 2 || timeoutMs <= 0) {
            return FloatArray(0)
        }

        val capped = if (candidates.size > MAX_ARBITRATE_CANDIDATES) {
            Array(MAX_ARBITRATE_CANDIDATES) { idx -> candidates[idx] }
        } else {
            candidates
        }

        // Cancel any previous in-flight arbitration so `:local_ai` never queues stale work.
        val previousId = activeRequestId.getAndSet(requestId)
        if (previousId > 0L && previousId != requestId) {
            runCatching { backend.cancelScoreRequest(previousId) }
        }

        return try {
            val scores = backend.scoreCandidatesBatch(
                prefixContext = prefixCtx.takeLast(MAX_PREFIX_CHARS),
                candidates = capped,
                timeoutMs = timeoutMs,
                requestId = requestId
            )
            if (activeRequestId.get() != requestId) {
                // Superseded while awaiting result -> discard stale scores cleanly.
                FloatArray(0)
            } else if (scores.size == capped.size) {
                scores
            } else {
                FloatArray(0)
            }
        } catch (_: Throwable) {
            FloatArray(0)
        } finally {
            activeRequestId.compareAndSet(requestId, 0L)
        }
    }

    fun cancelActive() {
        val current = activeRequestId.getAndSet(0L)
        if (current > 0L) {
            runCatching { backend.cancelScoreRequest(current) }
        }
    }

    fun cancel(requestId: Long) {
        if (requestId <= 0L) return
        activeRequestId.compareAndSet(requestId, 0L)
        runCatching { backend.cancelScoreRequest(requestId) }
    }

    /**
     * Merges L2 log-probability scores into the active candidate list under strict ADR-009 rules:
     * - If user is touching the strip ([touched]), returns unchanged.
     * - If [slot0Pinned] is true (Frame 1 already visible), NEVER swaps slot 0; inserts strong
     *   L2 winner at slot 1 (index 1).
     * - Only when `!slot0Pinned && !touched && allowSlot0OverrideWhenUntouched` AND L2 margin
     *   exceeds [EXTREME_SLOT0_OVERRIDE_MARGIN] may it replace slot 0.
     */
    fun <T> mergeArbiterScores(
        currentCandidates: List<T>,
        l2Scores: FloatArray,
        slot0Pinned: Boolean,
        touched: Boolean,
        allowSlot0OverrideWhenUntouched: Boolean = true
    ): ArbitrationMergeResult<T> {
        if (touched || currentCandidates.size < 2 || l2Scores.size < 2) {
            return ArbitrationMergeResult(
                candidates = currentCandidates,
                promotedToSlot0 = false,
                insertedAtSlot1 = false,
                winnerOriginalIndex = 0
            )
        }

        val evalCount = min(currentCandidates.size, l2Scores.size)
        val slot0Score = l2Scores[0]
        if (!slot0Score.isFinite()) {
            return ArbitrationMergeResult(currentCandidates, false, false, 0)
        }

        var bestIdx = 0
        var bestScore = slot0Score
        for (i in 1 until evalCount) {
            val s = l2Scores[i]
            if (s.isFinite() && s > bestScore) {
                bestScore = s
                bestIdx = i
            }
        }

        if (bestIdx == 0) {
            return ArbitrationMergeResult(currentCandidates, false, false, 0)
        }

        val l2Margin = bestScore - slot0Score
        if (l2Margin < MIN_PROMOTION_MARGIN) {
            return ArbitrationMergeResult(currentCandidates, false, false, 0)
        }

        val winner = currentCandidates[bestIdx]
        val reordered = ArrayList<T>(currentCandidates.size)

        if (!slot0Pinned && allowSlot0OverrideWhenUntouched && l2Margin >= EXTREME_SLOT0_OVERRIDE_MARGIN) {
            reordered.add(winner)
            for (i in currentCandidates.indices) {
                if (i != bestIdx) reordered.add(currentCandidates[i])
            }
            return ArbitrationMergeResult(
                candidates = reordered,
                promotedToSlot0 = true,
                insertedAtSlot1 = false,
                winnerOriginalIndex = bestIdx
            )
        }

        // Default ADR-009 safe path: keep visible slot 0 intact, promote winner to slot 1.
        reordered.add(currentCandidates[0])
        reordered.add(winner)
        for (i in 1 until currentCandidates.size) {
            if (i != bestIdx) reordered.add(currentCandidates[i])
        }
        return ArbitrationMergeResult(
            candidates = reordered,
            promotedToSlot0 = false,
            insertedAtSlot1 = true,
            winnerOriginalIndex = bestIdx
        )
    }

    /**
     * Queries live Android thermal & RAM headroom via [DeviceRamTierResolver] to gate L2 calls.
     */
    fun isDeviceHealthyForL2(
        context: Context,
        requiredRamMb: Int = DEFAULT_L2_RAM_MB
    ): Boolean {
        val ramCheck = runCatching {
            DeviceRamTierResolver.canLoadModel(context, approxRamMb = requiredRamMb)
        }.getOrNull()
        if (ramCheck != null && !ramCheck.allowed) return false

        val thermal = runCatching {
            DeviceRamTierResolver.checkThermalState(context)
        }.getOrNull()
        if (thermal != null && thermal.isThrottled) return false

        return true
    }

    companion object {
        const val MIN_SYLLABLES_FOR_L2: Int = 4
        const val AMBIGUITY_MARGIN_THRESHOLD: Float = 0.8f
        const val MAX_ARBITRATE_CANDIDATES: Int = 6
        const val DEFAULT_ARBITRATE_TIMEOUT_MS: Int = 80
        const val DEFAULT_L2_RAM_MB: Int = 600
        const val MAX_PREFIX_CHARS: Int = 256

        const val MIN_PROMOTION_MARGIN: Float = 0.35f
        const val EXTREME_SLOT0_OVERRIDE_MARGIN: Float = 1.60f
    }
}

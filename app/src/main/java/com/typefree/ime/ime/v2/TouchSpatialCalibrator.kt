package com.typefree.ime.ime.v2

import com.typefree.imecore.V2SpatialKey
import java.util.concurrent.ConcurrentHashMap

/**
 * Directional adjacency for a single keycap in normalized `[0, 1] x [0, 1]` key coordinates.
 */
data class KeyNeighborLayout(
    val left: Char? = null,
    val right: Char? = null,
    val top: Char? = null,
    val bottom: Char? = null
)

data class KeyCalibrationState(
    val muX: Float = 0.5f,
    val muY: Float = 0.5f,
    val sampleCount: Int = 0
)

/**
 * Online per-key thumb-offset EMA calibrator and 2D Gaussian spatial edge-tap generator (ADR-008).
 *
 * Design constraints:
 * - Tracks per-key hit center `(muX, muY)` via EMA with strict bounded clamp (`±0.18` around `0.5`)
 *   so calibration corrects persistent thumb bias without ever drifting off-key.
 * - Cross-key spatial neighbor edges (`altKey1`, `altKey2`) are emitted ONLY when:
 *   1. [enabled] is true (explicit setting or low-confidence retry), AND
 *   2. The calibrated tap lands inside the outer `< 30%` edge margin of the keycap.
 *   Center taps NEVER inject cross-key collision noise.
 */
class TouchSpatialCalibrator(
    private val emaAlpha: Float = DEFAULT_EMA_ALPHA,
    private val maxOffsetClamp: Float = DEFAULT_MAX_OFFSET_CLAMP,
    private val edgeMarginThreshold: Float = DEFAULT_EDGE_MARGIN_THRESHOLD,
    private val gaussianSigma: Float = DEFAULT_GAUSSIAN_SIGMA
) {

    private val calibrationByKey = ConcurrentHashMap<Char, KeyCalibrationState>()

    /**
     * Records a confirmed successful tap on [keyId] at normalized keycap coordinates
     * `normX in [0, 1]`, `normY in [0, 1]`. Strictly no-ops in [incognito] mode.
     */
    fun recordTapSuccess(
        keyId: Char,
        normX: Float,
        normY: Float,
        incognito: Boolean = false
    ) {
        if (incognito) return
        if (!normX.isFinite() || !normY.isFinite()) return

        val clampedX = normX.coerceIn(0f, 1f)
        val clampedY = normY.coerceIn(0f, 1f)
        val minCenter = 0.5f - maxOffsetClamp
        val maxCenter = 0.5f + maxOffsetClamp

        calibrationByKey.compute(keyId) { _, prev ->
            val current = prev ?: KeyCalibrationState()
            val nextMuX = (current.muX * (1f - emaAlpha) + clampedX * emaAlpha).coerceIn(minCenter, maxCenter)
            val nextMuY = (current.muY * (1f - emaAlpha) + clampedY * emaAlpha).coerceIn(minCenter, maxCenter)
            KeyCalibrationState(
                muX = nextMuX,
                muY = nextMuY,
                sampleCount = (current.sampleCount + 1).coerceAtMost(MAX_SAMPLE_COUNT)
            )
        }
    }

    fun getCalibrationState(keyId: Char): KeyCalibrationState {
        return calibrationByKey[keyId] ?: KeyCalibrationState()
    }

    fun getCalibratedCenter(keyId: Char): Pair<Float, Float> {
        val state = calibrationByKey[keyId] ?: return 0.5f to 0.5f
        val blend = (state.sampleCount.toFloat() / WARMUP_SAMPLES.toFloat()).coerceIn(0f, 1f)
        val effX = 0.5f + (state.muX - 0.5f) * blend
        val effY = 0.5f + (state.muY - 0.5f) * blend
        return effX to effY
    }

    fun snapshotCalibration(): Map<Char, KeyCalibrationState> = HashMap(calibrationByKey)

    fun restoreCalibration(states: Map<Char, KeyCalibrationState>) {
        calibrationByKey.clear()
        val minCenter = 0.5f - maxOffsetClamp
        val maxCenter = 0.5f + maxOffsetClamp
        for ((k, v) in states) {
            if (!v.muX.isFinite() || !v.muY.isFinite()) continue
            calibrationByKey[k] = KeyCalibrationState(
                muX = v.muX.coerceIn(minCenter, maxCenter),
                muY = v.muY.coerceIn(minCenter, maxCenter),
                sampleCount = v.sampleCount.coerceIn(0, MAX_SAMPLE_COUNT)
            )
        }
    }

    fun resetCalibration() {
        calibrationByKey.clear()
    }

    /**
     * Builds a [V2SpatialKey] for native `TypeNeoV2Bridge` decoding.
     *
     * Matches pinned Wave 2 contract:
     * `buildSpatialKey(keyId, normX, normY, layoutNeighbors, enabled): V2SpatialKey`
     */
    fun buildSpatialKey(
        keyId: Char,
        normX: Float,
        normY: Float,
        layoutNeighbors: Map<Char, KeyNeighborLayout> = DEFAULT_NEIGHBOR_LAYOUT,
        enabled: Boolean = false
    ): V2SpatialKey {
        if (!enabled || !normX.isFinite() || !normY.isFinite()) {
            return V2SpatialKey(keyChar = keyId)
        }

        val neighbors = layoutNeighbors[keyId] ?: return V2SpatialKey(keyChar = keyId)
        val (centerX, centerY) = getCalibratedCenter(keyId)
        val adjX = (normX.coerceIn(0f, 1f) - (centerX - 0.5f)).coerceIn(0f, 1f)
        val adjY = (normY.coerceIn(0f, 1f) - (centerY - 0.5f)).coerceIn(0f, 1f)

        val candidates = ArrayList<Pair<Char, Float>>(2)

        // Horizontal edge check (< 30% from left or right edge)
        if (adjX < edgeMarginThreshold && neighbors.left != null) {
            val penalty = computeGaussianEdgePenalty(adjX, adjY, neighborCenterX = -0.5f, neighborCenterY = 0.5f)
            candidates.add(neighbors.left to penalty)
        } else if (adjX > (1f - edgeMarginThreshold) && neighbors.right != null) {
            val penalty = computeGaussianEdgePenalty(adjX, adjY, neighborCenterX = 1.5f, neighborCenterY = 0.5f)
            candidates.add(neighbors.right to penalty)
        }

        // Vertical edge check (< 30% from top or bottom edge)
        if (adjY < edgeMarginThreshold && neighbors.top != null) {
            val penalty = computeGaussianEdgePenalty(adjX, adjY, neighborCenterX = 0.5f, neighborCenterY = -0.5f)
            candidates.add(neighbors.top to penalty)
        } else if (adjY > (1f - edgeMarginThreshold) && neighbors.bottom != null) {
            val penalty = computeGaussianEdgePenalty(adjX, adjY, neighborCenterX = 0.5f, neighborCenterY = 1.5f)
            candidates.add(neighbors.bottom to penalty)
        }

        if (candidates.isEmpty()) {
            return V2SpatialKey(keyChar = keyId)
        }

        // Less negative penalty = closer / more likely neighbor.
        candidates.sortByDescending { it.second }
        val alt1 = candidates[0]
        val alt2 = candidates.getOrNull(1)
        return V2SpatialKey(
            keyChar = keyId,
            altKey1 = alt1.first,
            altPenalty1 = alt1.second,
            altKey2 = alt2?.first ?: '\u0000',
            altPenalty2 = alt2?.second ?: 0f
        )
    }

    /**
     * Convenience overload accepting flat neighbor lists `[left, right, top, bottom]` (or fewer).
     */
    fun buildSpatialKeyFromLists(
        keyId: Char,
        normX: Float,
        normY: Float,
        layoutNeighbors: Map<Char, List<Char>>,
        enabled: Boolean = false
    ): V2SpatialKey {
        val raw = layoutNeighbors[keyId]
        val mapped = if (raw != null) {
            mapOf(
                keyId to KeyNeighborLayout(
                    left = raw.getOrNull(0),
                    right = raw.getOrNull(1),
                    top = raw.getOrNull(2),
                    bottom = raw.getOrNull(3)
                )
            )
        } else {
            DEFAULT_NEIGHBOR_LAYOUT
        }
        return buildSpatialKey(keyId, normX, normY, mapped, enabled)
    }

    private fun computeGaussianEdgePenalty(
        adjX: Float,
        adjY: Float,
        neighborCenterX: Float,
        neighborCenterY: Float
    ): Float {
        val dSelfSq = (adjX - 0.5f) * (adjX - 0.5f) + (adjY - 0.5f) * (adjY - 0.5f)
        val dAltSq = (adjX - neighborCenterX) * (adjX - neighborCenterX) +
            (adjY - neighborCenterY) * (adjY - neighborCenterY)
        val denom = 2f * gaussianSigma * gaussianSigma
        val logLikelihoodDelta = ((dAltSq - dSelfSq) / denom).coerceIn(MIN_SPATIAL_PENALTY, MAX_SPATIAL_PENALTY)
        return -logLikelihoodDelta
    }

    companion object {
        const val DEFAULT_EMA_ALPHA: Float = 0.08f
        const val DEFAULT_MAX_OFFSET_CLAMP: Float = 0.18f
        const val DEFAULT_EDGE_MARGIN_THRESHOLD: Float = 0.30f
        const val DEFAULT_GAUSSIAN_SIGMA: Float = 0.42f
        const val MIN_SPATIAL_PENALTY: Float = 0.30f
        const val MAX_SPATIAL_PENALTY: Float = 4.50f
        private const val WARMUP_SAMPLES: Int = 5
        private const val MAX_SAMPLE_COUNT: Int = 100_000

        /**
         * 14-key Xiaohe layout neighbors matching [com.typefree.ime.ime.engine.Flypy14KeyHelper.KEY_ROWS]:
         * Row 1: Q  E  T  U  O
         * Row 2: A  D  G  J  l
         * Row 3:    Z  C  B  m
         */
        val FLYPY14_NEIGHBOR_LAYOUT: Map<Char, KeyNeighborLayout> = mapOf(
            'Q' to KeyNeighborLayout(left = null, right = 'E', top = null, bottom = 'A'),
            'E' to KeyNeighborLayout(left = 'Q', right = 'T', top = null, bottom = 'D'),
            'T' to KeyNeighborLayout(left = 'E', right = 'U', top = null, bottom = 'G'),
            'U' to KeyNeighborLayout(left = 'T', right = 'O', top = null, bottom = 'J'),
            'O' to KeyNeighborLayout(left = 'U', right = null, top = null, bottom = 'l'),

            'A' to KeyNeighborLayout(left = null, right = 'D', top = 'Q', bottom = 'Z'),
            'D' to KeyNeighborLayout(left = 'A', right = 'G', top = 'E', bottom = 'Z'),
            'G' to KeyNeighborLayout(left = 'D', right = 'J', top = 'T', bottom = 'C'),
            'J' to KeyNeighborLayout(left = 'G', right = 'l', top = 'U', bottom = 'B'),
            'l' to KeyNeighborLayout(left = 'J', right = null, top = 'O', bottom = 'm'),

            'Z' to KeyNeighborLayout(left = null, right = 'C', top = 'D', bottom = null),
            'C' to KeyNeighborLayout(left = 'Z', right = 'B', top = 'G', bottom = null),
            'B' to KeyNeighborLayout(left = 'C', right = 'm', top = 'J', bottom = null),
            'm' to KeyNeighborLayout(left = 'B', right = null, top = 'l', bottom = null)
        )

        /**
         * Standard 26-key QWERTY neighbor table (for 26-key exact Xiaohe lowercase keys).
         */
        val QWERTY_NEIGHBOR_LAYOUT: Map<Char, KeyNeighborLayout> = mapOf(
            'q' to KeyNeighborLayout(null, 'w', null, 'a'),
            'w' to KeyNeighborLayout('q', 'e', null, 's'),
            'e' to KeyNeighborLayout('w', 'r', null, 'd'),
            'r' to KeyNeighborLayout('e', 't', null, 'f'),
            't' to KeyNeighborLayout('r', 'y', null, 'g'),
            'y' to KeyNeighborLayout('t', 'u', null, 'h'),
            'u' to KeyNeighborLayout('y', 'i', null, 'j'),
            'i' to KeyNeighborLayout('u', 'o', null, 'k'),
            'o' to KeyNeighborLayout('i', 'p', null, 'l'),
            'p' to KeyNeighborLayout('o', null, null, 'l'),

            'a' to KeyNeighborLayout(null, 's', 'q', 'z'),
            's' to KeyNeighborLayout('a', 'd', 'w', 'x'),
            'd' to KeyNeighborLayout('s', 'f', 'e', 'c'),
            'f' to KeyNeighborLayout('d', 'g', 'r', 'v'),
            'g' to KeyNeighborLayout('f', 'h', 't', 'b'),
            'h' to KeyNeighborLayout('g', 'j', 'y', 'n'),
            'j' to KeyNeighborLayout('h', 'k', 'u', 'm'),
            'k' to KeyNeighborLayout('j', 'l', 'i', 'm'),
            'l' to KeyNeighborLayout('k', null, 'o', null),

            'z' to KeyNeighborLayout(null, 'x', 'a', null),
            'x' to KeyNeighborLayout('z', 'c', 's', null),
            'c' to KeyNeighborLayout('x', 'v', 'd', null),
            'v' to KeyNeighborLayout('c', 'b', 'f', null),
            'b' to KeyNeighborLayout('v', 'n', 'g', null),
            'n' to KeyNeighborLayout('b', 'm', 'h', null),
            'm' to KeyNeighborLayout('n', null, 'j', null)
        )

        /**
         * Unified default table: 14-key uppercase/single tokens (`Q/E/T/U/O/A/D/G/J/l/Z/C/B/m`)
         * take priority over lowercase 26-key entries where keys don't collide; callers in 26-key
         * mode can explicitly pass [QWERTY_NEIGHBOR_LAYOUT].
         */
        val DEFAULT_NEIGHBOR_LAYOUT: Map<Char, KeyNeighborLayout> =
            QWERTY_NEIGHBOR_LAYOUT + FLYPY14_NEIGHBOR_LAYOUT
    }
}

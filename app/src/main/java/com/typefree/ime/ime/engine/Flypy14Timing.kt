package com.typefree.ime.ime.engine

import com.typefree.ime.ime.flypy.FlypyCandidate
import java.util.Arrays

/**
 * In-process runtime timing diagnostics for Flypy 14-key async candidate pipeline (P6.0).
 *
 * Privacy & performance contract:
 * - Disabled by default, in-memory only, cleared immediately when disabled.
 * - Never stores any text, codes, candidates, text hashes, user/editor identifiers, or logs.
 * - Uses only [System.identityHashCode] for the active generation to distinguish drawn vs committed
 *   candidate list versions; stale generations, empty lists, invalid commit indices, and
 *   unrecognized list instances are discarded.
 * - Thread-safe with minimal critical sections; never performs IO, engine calls, or blocking work
 *   while holding the lock.
 *
 * Semantics notes:
 * - [scored] is called only when async compute produces a non-empty candidate update ("生成更新").
 * - [expired] covers stale/expired generations or compute paths that yielded no update ("失效或未更新").
 * - [generatedUnpublishedCount] counts generations that produced a non-empty update but terminated
 *   without publishing ("生成但未发布").
 * - Arrival buckets are cumulative thresholds: <1ms / <=50ms / <=100ms / <=180ms, plus >180ms.
 * - Duplicate or late callbacks after terminal state or commit are ignored to prevent double-counting.
 */
internal object Flypy14Timing {

    private const val MAX_SAMPLES = 512
    private const val NS_1_MS = 1_000_000L
    private const val NS_50_MS = 50_000_000L
    private const val NS_100_MS = 100_000_000L
    private const val NS_180_MS = 180_000_000L

    private const val TERMINAL_NONE = 0
    private const val TERMINAL_PUBLISHED = 1
    private const val TERMINAL_TIMEOUT = 2
    private const val TERMINAL_EXPIRED = 3

    /** Injectable monotonic nanosecond clock for unit tests. */
    @Volatile
    internal var clockNs: () -> Long = System::nanoTime

    @Volatile
    private var enabledFlag: Boolean = false

    val enabled: Boolean
        get() = enabledFlag

    private val lock = Any()

    // Active generation state (cleared on begin / end / reset / disable; never persisted)
    private var hasActive = false
    private var activeGen = 0L
    private var activeStartNs = 0L
    private var immediateRecorded = false
    private var hasImmediateList = false
    private var immediateListId = 0
    private var queuedRecorded = false
    private var queuedNs = 0L
    private var startedRecorded = false
    private var generatedUpdateRecorded = false
    private var hasPublishedList = false
    private var publishedListId = 0
    private var terminalState = TERMINAL_NONE
    private var firstDrawnRecorded = false
    private var hasLastDrawn = false
    private var lastDrawnListId = 0
    private var firstTouchRecorded = false
    private var firstTouchHadDrawn = false
    private var firstTouchLastDrawnListId = 0
    private var committed = false

    // Bounded numeric aggregates
    private var generations = 0L
    private var immediateCount = 0L
    private var queuedCount = 0L
    private var startedCount = 0L
    private var generatedUpdateCount = 0L
    private var publishedCount = 0L
    private var timeoutCount = 0L
    private var expiredCount = 0L
    private var supersededCount = 0L
    private var notStartedCount = 0L
    private var generatedUnpublishedCount = 0L
    private var firstDrawnCount = 0L
    private var firstTouchCount = 0L
    private var firstSlotCommitCount = 0L
    private var nonFirstSlotCommitCount = 0L
    private var commitVersionDiffCount = 0L
    private var commitVersionSameCount = 0L
    private var commitBeforeDrawCount = 0L
    private var touchCommitVersionDiffCount = 0L
    private var touchBeforeDrawCommitCount = 0L

    private val immediateArrivals = ArrivalBuckets()
    private val rerankArrivals = ArrivalBuckets()

    private val firstDrawnLatencies = LatencyRing(MAX_SAMPLES)
    private val firstTouchLatencies = LatencyRing(MAX_SAMPLES)
    private val commitLatencies = LatencyRing(MAX_SAMPLES)
    private val queueWaitLatencies = LatencyRing(MAX_SAMPLES)
    private val queueToPublishLatencies = LatencyRing(MAX_SAMPLES)
    private val publishLatencies = LatencyRing(MAX_SAMPLES)

    fun setEnabled(value: Boolean) {
        synchronized(lock) {
            if (!value) {
                enabledFlag = false
                clearAllLocked()
            } else if (!enabledFlag) {
                clearAllLocked()
                enabledFlag = true
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            clearAllLocked()
        }
    }

    internal fun resetClock() {
        clockNs = System::nanoTime
    }

    fun begin(gen: Long, enabledForInput: Boolean, startNs: Long) {
        if (!enabledFlag) return
        synchronized(lock) {
            if (!enabledFlag) return
            if (enabledForInput && hasActive && gen == activeGen) return
            finalizeActiveLocked()
            clearActiveLocked()
            if (!enabledForInput) return

            hasActive = true
            activeGen = gen
            activeStartNs = startNs
            generations++
        }
    }

    /** Records immediate candidate availability; ignores empty lists and duplicate/late callbacks. */
    fun immediate(gen: Long, candidates: List<FlypyCandidate>) {
        if (!enabledFlag || candidates.isEmpty()) return
        val listId = System.identityHashCode(candidates)
        synchronized(lock) {
            if (!enabledFlag || !hasActive || gen != activeGen) return
            if (immediateRecorded || terminalState != TERMINAL_NONE || committed) return

            immediateRecorded = true
            hasImmediateList = true
            immediateListId = listId
            immediateCount++
            immediateArrivals.record(elapsedNs(activeStartNs, clockNs.invoke()))
        }
    }

    fun queued(gen: Long) {
        if (!enabledFlag) return
        synchronized(lock) {
            if (!enabledFlag || !hasActive || gen != activeGen) return
            if (queuedRecorded || startedRecorded || generatedUpdateRecorded ||
                terminalState != TERMINAL_NONE || committed
            ) {
                return
            }

            queuedRecorded = true
            queuedNs = clockNs.invoke()
            queuedCount++
        }
    }

    fun started(gen: Long) {
        if (!enabledFlag) return
        synchronized(lock) {
            if (!enabledFlag || !hasActive || gen != activeGen) return
            if (startedRecorded || generatedUpdateRecorded ||
                terminalState != TERMINAL_NONE || committed
            ) {
                return
            }

            startedRecorded = true
            startedCount++
            if (queuedRecorded) {
                queueWaitLatencies.record(elapsedNs(queuedNs, clockNs.invoke()))
            }
        }
    }

    /** Records that async compute generated a non-empty candidate update ("生成更新"). */
    fun scored(gen: Long) {
        if (!enabledFlag) return
        synchronized(lock) {
            if (!enabledFlag || !hasActive || gen != activeGen) return
            if (generatedUpdateRecorded || terminalState != TERMINAL_NONE || committed) return

            generatedUpdateRecorded = true
            generatedUpdateCount++
        }
    }

    fun published(gen: Long, candidates: List<FlypyCandidate>) {
        if (!enabledFlag || candidates.isEmpty()) return
        val listId = System.identityHashCode(candidates)
        synchronized(lock) {
            if (!enabledFlag || !hasActive || gen != activeGen) return
            if (terminalState != TERMINAL_NONE || committed) return

            val now = clockNs.invoke()
            terminalState = TERMINAL_PUBLISHED
            hasPublishedList = true
            publishedListId = listId
            publishedCount++

            val fromStartNs = elapsedNs(activeStartNs, now)
            rerankArrivals.record(fromStartNs)
            publishLatencies.record(fromStartNs)
            if (queuedRecorded) {
                queueToPublishLatencies.record(elapsedNs(queuedNs, now))
            }
        }
    }

    /** Records an expired generation or a compute run that produced no update ("失效或未更新"). */
    fun expired(gen: Long) {
        if (!enabledFlag) return
        synchronized(lock) {
            if (!enabledFlag || !hasActive || gen != activeGen) return
            if (terminalState != TERMINAL_NONE) return

            terminalState = TERMINAL_EXPIRED
            expiredCount++
            if (generatedUpdateRecorded) {
                generatedUnpublishedCount++
            } else if (!startedRecorded) {
                notStartedCount++
            }
        }
    }

    fun timeout(gen: Long) {
        if (!enabledFlag) return
        synchronized(lock) {
            if (!enabledFlag || !hasActive || gen != activeGen) return
            if (terminalState != TERMINAL_NONE) return

            terminalState = TERMINAL_TIMEOUT
            timeoutCount++
            if (generatedUpdateRecorded) {
                generatedUnpublishedCount++
            } else if (!startedRecorded) {
                notStartedCount++
            }
        }
    }

    /** Records a drawn candidate list for the active generation; ignores empty or stale lists. */
    fun drawn(candidates: List<FlypyCandidate>) {
        if (!enabledFlag || candidates.isEmpty()) return
        val listId = System.identityHashCode(candidates)
        synchronized(lock) {
            if (!enabledFlag || !hasActive || committed) return
            if (!matchesActiveListLocked(listId)) return
            // Do not regress last drawn version back to immediate after published list was drawn.
            if (hasLastDrawn && hasPublishedList &&
                lastDrawnListId == publishedListId && listId != publishedListId
            ) {
                return
            }

            hasLastDrawn = true
            lastDrawnListId = listId
            if (!firstDrawnRecorded) {
                firstDrawnRecorded = true
                firstDrawnCount++
                firstDrawnLatencies.record(elapsedNs(activeStartNs, clockNs.invoke()))
            }
        }
    }

    /** Records the first touch after key begin and snapshots the last drawn list version. */
    fun touch() {
        if (!enabledFlag) return
        synchronized(lock) {
            if (!enabledFlag || !hasActive || committed || firstTouchRecorded) return

            firstTouchRecorded = true
            firstTouchHadDrawn = hasLastDrawn
            firstTouchLastDrawnListId = if (hasLastDrawn) lastDrawnListId else 0
            firstTouchCount++
            firstTouchLatencies.record(elapsedNs(activeStartNs, clockNs.invoke()))
        }
    }

    /** Records the first valid commit for the active generation; ignores empty lists or invalid indices. */
    fun commit(candidates: List<FlypyCandidate>, index: Int) {
        if (!enabledFlag || candidates.isEmpty() || index !in candidates.indices) return
        val listId = System.identityHashCode(candidates)
        synchronized(lock) {
            if (!enabledFlag || !hasActive || committed) return
            if (!matchesActiveListLocked(listId)) return

            committed = true
            commitLatencies.record(elapsedNs(activeStartNs, clockNs.invoke()))
            if (index == 0) {
                firstSlotCommitCount++
            } else {
                nonFirstSlotCommitCount++
            }

            if (hasLastDrawn) {
                if (listId != lastDrawnListId) {
                    commitVersionDiffCount++
                } else {
                    commitVersionSameCount++
                }
            } else {
                commitBeforeDrawCount++
            }

            if (firstTouchRecorded) {
                if (firstTouchHadDrawn) {
                    if (listId != firstTouchLastDrawnListId) {
                        touchCommitVersionDiffCount++
                    }
                } else {
                    touchBeforeDrawCommitCount++
                }
            }
        }
    }

    fun end() {
        if (!enabledFlag) return
        synchronized(lock) {
            if (!enabledFlag) return
            finalizeActiveLocked()
            clearActiveLocked()
        }
    }

    fun summary(): String {
        val snap = synchronized(lock) {
            Snapshot(
                enabled = enabledFlag,
                generations = generations,
                immediateCount = immediateCount,
                queuedCount = queuedCount,
                startedCount = startedCount,
                generatedUpdateCount = generatedUpdateCount,
                publishedCount = publishedCount,
                timeoutCount = timeoutCount,
                expiredCount = expiredCount,
                supersededCount = supersededCount,
                notStartedCount = notStartedCount,
                generatedUnpublishedCount = generatedUnpublishedCount,
                firstDrawnCount = firstDrawnCount,
                firstTouchCount = firstTouchCount,
                firstSlotCommitCount = firstSlotCommitCount,
                nonFirstSlotCommitCount = nonFirstSlotCommitCount,
                commitVersionDiffCount = commitVersionDiffCount,
                commitVersionSameCount = commitVersionSameCount,
                commitBeforeDrawCount = commitBeforeDrawCount,
                touchCommitVersionDiffCount = touchCommitVersionDiffCount,
                touchBeforeDrawCommitCount = touchBeforeDrawCommitCount,
                immediateUnder1 = immediateArrivals.under1Ms,
                immediate50 = immediateArrivals.within50Ms,
                immediate100 = immediateArrivals.within100Ms,
                immediate180 = immediateArrivals.within180Ms,
                immediateOver180 = immediateArrivals.over180Ms,
                rerankUnder1 = rerankArrivals.under1Ms,
                rerank50 = rerankArrivals.within50Ms,
                rerank100 = rerankArrivals.within100Ms,
                rerank180 = rerankArrivals.within180Ms,
                rerankOver180 = rerankArrivals.over180Ms,
                firstDrawnSamples = firstDrawnLatencies.snapshot(),
                firstTouchSamples = firstTouchLatencies.snapshot(),
                commitSamples = commitLatencies.snapshot(),
                queueWaitSamples = queueWaitLatencies.snapshot(),
                queueToPublishSamples = queueToPublishLatencies.snapshot(),
                publishSamples = publishLatencies.snapshot()
            )
        }

        val statusText = if (snap.enabled) "已开启" else "已关闭"
        val sb = StringBuilder(512)
        sb.append("小鹤14键时序诊断（").append(statusText).append("，仅本进程，无文本明细）\n")
        sb.append("代次: ").append(snap.generations)
            .append(" | 即时可用 ").append(snap.immediateCount)
            .append(" | 排队 ").append(snap.queuedCount)
            .append(" | 开算 ").append(snap.startedCount)
            .append(" | 生成更新 ").append(snap.generatedUpdateCount).append('\n')
        sb.append("重排结果: 发布 ").append(snap.publishedCount)
            .append(" | 超时 ").append(snap.timeoutCount)
            .append(" | 失效或未更新 ").append(snap.expiredCount)
            .append(" | 旧代取消 ").append(snap.supersededCount)
            .append(" | 未开始 ").append(snap.notStartedCount)
            .append(" | 生成但未发布 ").append(snap.generatedUnpublishedCount).append('\n')
        sb.append("即时到达(<1/≤50/≤100/≤180ms, >180ms): ")
            .append(snap.immediateUnder1).append('/')
            .append(snap.immediate50).append('/')
            .append(snap.immediate100).append('/')
            .append(snap.immediate180).append(", ")
            .append(snap.immediateOver180).append('\n')
        sb.append("重排到达(<1/≤50/≤100/≤180ms, >180ms): ")
            .append(snap.rerankUnder1).append('/')
            .append(snap.rerank50).append('/')
            .append(snap.rerank100).append('/')
            .append(snap.rerank180).append(", ")
            .append(snap.rerankOver180).append('\n')
        sb.append("延迟P50/P95(ms): 首绘 ").append(formatPercentiles(snap.firstDrawnSamples))
            .append(" | 首触 ").append(formatPercentiles(snap.firstTouchSamples))
            .append(" | 提交 ").append(formatPercentiles(snap.commitSamples))
            .append(" | 排队等算 ").append(formatPercentiles(snap.queueWaitSamples))
            .append(" | 排队→发布 ").append(formatPercentiles(snap.queueToPublishSamples))
            .append(" | 重排发布 ").append(formatPercentiles(snap.publishSamples)).append('\n')
        sb.append("交互提交: 首绘 ").append(snap.firstDrawnCount)
            .append(" | 首触 ").append(snap.firstTouchCount)
            .append(" | 首位 ").append(snap.firstSlotCommitCount)
            .append(" | 非首位 ").append(snap.nonFirstSlotCommitCount)
            .append(" | 绘/提版本不同 ").append(snap.commitVersionDiffCount)
            .append("（版本差异不等于选错）")
            .append(" | 同版 ").append(snap.commitVersionSameCount)
            .append(" | 未绘即提 ").append(snap.commitBeforeDrawCount)
            .append(" | 首触绘/提版本不同 ").append(snap.touchCommitVersionDiffCount)
            .append(" | 首触未绘 ").append(snap.touchBeforeDrawCommitCount)
        return sb.toString()
    }

    private fun finalizeActiveLocked() {
        if (!hasActive || terminalState != TERMINAL_NONE) return
        if (!queuedRecorded && !startedRecorded) {
            notStartedCount++
        } else {
            supersededCount++
            if (generatedUpdateRecorded) {
                generatedUnpublishedCount++
            } else if (!startedRecorded) {
                notStartedCount++
            }
        }
    }

    private fun matchesActiveListLocked(listId: Int): Boolean {
        return (hasPublishedList && listId == publishedListId) ||
            (hasImmediateList && listId == immediateListId)
    }

    private fun clearActiveLocked() {
        hasActive = false
        activeGen = 0L
        activeStartNs = 0L
        immediateRecorded = false
        hasImmediateList = false
        immediateListId = 0
        queuedRecorded = false
        queuedNs = 0L
        startedRecorded = false
        generatedUpdateRecorded = false
        hasPublishedList = false
        publishedListId = 0
        terminalState = TERMINAL_NONE
        firstDrawnRecorded = false
        hasLastDrawn = false
        lastDrawnListId = 0
        firstTouchRecorded = false
        firstTouchHadDrawn = false
        firstTouchLastDrawnListId = 0
        committed = false
    }

    private fun clearAllLocked() {
        clearActiveLocked()
        generations = 0L
        immediateCount = 0L
        queuedCount = 0L
        startedCount = 0L
        generatedUpdateCount = 0L
        publishedCount = 0L
        timeoutCount = 0L
        expiredCount = 0L
        supersededCount = 0L
        notStartedCount = 0L
        generatedUnpublishedCount = 0L
        firstDrawnCount = 0L
        firstTouchCount = 0L
        firstSlotCommitCount = 0L
        nonFirstSlotCommitCount = 0L
        commitVersionDiffCount = 0L
        commitVersionSameCount = 0L
        commitBeforeDrawCount = 0L
        touchCommitVersionDiffCount = 0L
        touchBeforeDrawCommitCount = 0L
        immediateArrivals.clear()
        rerankArrivals.clear()
        firstDrawnLatencies.clear()
        firstTouchLatencies.clear()
        commitLatencies.clear()
        queueWaitLatencies.clear()
        queueToPublishLatencies.clear()
        publishLatencies.clear()
    }

    private fun elapsedNs(startNs: Long, endNs: Long): Long {
        val diff = endNs - startNs
        return if (diff > 0L) diff else 0L
    }

    private fun formatPercentiles(samples: LongArray): String {
        val n = samples.size
        if (n == 0) return "-/-"
        Arrays.sort(samples)
        val p50Index = ((n * 50 + 99) / 100 - 1).coerceIn(0, n - 1)
        val p95Index = ((n * 95 + 99) / 100 - 1).coerceIn(0, n - 1)
        return "${formatMs(samples[p50Index])}/${formatMs(samples[p95Index])}"
    }

    private fun formatMs(ns: Long): String {
        val tenths = (ns + 50_000L) / 100_000L
        val whole = tenths / 10L
        val frac = tenths % 10L
        return "$whole.$frac"
    }

    /** Cumulative arrival latency buckets: <1ms, <=50ms, <=100ms, <=180ms, and >180ms. */
    private class ArrivalBuckets {
        var under1Ms = 0L
        var within50Ms = 0L
        var within100Ms = 0L
        var within180Ms = 0L
        var over180Ms = 0L

        fun record(durationNs: Long) {
            val clamped = if (durationNs > 0L) durationNs else 0L
            if (clamped < NS_1_MS) under1Ms++
            if (clamped <= NS_50_MS) within50Ms++
            if (clamped <= NS_100_MS) within100Ms++
            if (clamped <= NS_180_MS) within180Ms++ else over180Ms++
        }

        fun clear() {
            under1Ms = 0L
            within50Ms = 0L
            within100Ms = 0L
            within180Ms = 0L
            over180Ms = 0L
        }
    }

    private class LatencyRing(private val capacity: Int) {
        private val values = LongArray(capacity)
        private var count = 0
        private var writeIndex = 0

        fun record(durationNs: Long) {
            values[writeIndex] = if (durationNs > 0L) durationNs else 0L
            writeIndex = (writeIndex + 1) % capacity
            if (count < capacity) count++
        }

        fun clear() {
            count = 0
            writeIndex = 0
        }

        fun snapshot(): LongArray {
            if (count == 0) return LongArray(0)
            return values.copyOf(count)
        }
    }

    private class Snapshot(
        val enabled: Boolean,
        val generations: Long,
        val immediateCount: Long,
        val queuedCount: Long,
        val startedCount: Long,
        val generatedUpdateCount: Long,
        val publishedCount: Long,
        val timeoutCount: Long,
        val expiredCount: Long,
        val supersededCount: Long,
        val notStartedCount: Long,
        val generatedUnpublishedCount: Long,
        val firstDrawnCount: Long,
        val firstTouchCount: Long,
        val firstSlotCommitCount: Long,
        val nonFirstSlotCommitCount: Long,
        val commitVersionDiffCount: Long,
        val commitVersionSameCount: Long,
        val commitBeforeDrawCount: Long,
        val touchCommitVersionDiffCount: Long,
        val touchBeforeDrawCommitCount: Long,
        val immediateUnder1: Long,
        val immediate50: Long,
        val immediate100: Long,
        val immediate180: Long,
        val immediateOver180: Long,
        val rerankUnder1: Long,
        val rerank50: Long,
        val rerank100: Long,
        val rerank180: Long,
        val rerankOver180: Long,
        val firstDrawnSamples: LongArray,
        val firstTouchSamples: LongArray,
        val commitSamples: LongArray,
        val queueWaitSamples: LongArray,
        val queueToPublishSamples: LongArray,
        val publishSamples: LongArray
    )
}

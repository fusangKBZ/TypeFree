package com.typefree.ime.ime.engine

import com.typefree.core.ime.lexicon.ExternalLexiconParser
import com.typefree.core.ime.lexicon.LocalHanziPinyinConverter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Only explicit user choices are learned.
 * Preceding context is reduced to an irreversible digest of at most 2 trailing Hanzi;
 * no surrounding text, editor identifiers, credentials, or raw input logs are stored.
 */
internal class SelectionHistory(
    private val clock: () -> Long = System::currentTimeMillis,
    private val changed: () -> Unit = {}
) {
    data class Pick(val word: String, val strength: Double, val rank: Int, val time: Long) {
        fun weight(now: Long) = strength * 0.5.pow((now - time).coerceAtLeast(0) / HALF_LIFE_MS)
    }

    private data class ContextKey(val key: String, val ctxHash: String)

    private data class PenaltyKey(val key: String, val ctxHash: String?, val word: String)

    private data class Penalty(val amount: Double, val time: Long) {
        fun weight(now: Long) = amount * 0.5.pow((now - time).coerceAtLeast(0) / PENALTY_HALF_LIFE_MS)
    }

    internal data class PairEdgeKey(val winner: String, val loser: String)

    internal data class PairwiseEdge(
        val winner: String,
        val loser: String,
        val margin: Double,
        val explicitCount: Int,
        val isPersonal: Boolean,
        val time: Long
    ) {
        fun decayedMargin(now: Long): Double =
            margin * 0.5.pow((now - time).coerceAtLeast(0L) / PAIRWISE_HALF_LIFE_MS)
    }

    internal data class PairwiseSuppression(
        val word: String,
        val amount: Double,
        val time: Long
    ) {
        fun decayedAmount(now: Long): Double =
            amount * 0.5.pow((now - time).coerceAtLeast(0L) / PENALTY_HALF_LIFE_MS)
    }

    internal data class PairwiseBucketView(
        val edges: Map<PairEdgeKey, PairwiseEdge>,
        val suppressions: Map<String, PairwiseSuppression>
    ) {
        val isEmpty: Boolean
            get() = edges.isEmpty() && suppressions.isEmpty()
    }

    private class MutablePairwiseBucket(
        val edges: LinkedHashMap<PairEdgeKey, PairwiseEdge> = linkedMapOf(),
        val suppressions: LinkedHashMap<String, PairwiseSuppression> = linkedMapOf()
    ) {
        val isEmpty: Boolean
            get() = edges.isEmpty() && suppressions.isEmpty()

        fun toView(): PairwiseBucketView = PairwiseBucketView(
            edges = if (edges.isEmpty()) emptyMap() else LinkedHashMap(edges),
            suppressions = if (suppressions.isEmpty()) emptyMap() else LinkedHashMap(suppressions)
        )
    }

    internal data class PairwiseBackoffBuckets(
        val ctx2: PairwiseBucketView?,
        val ctx1: PairwiseBucketView?,
        val global: PairwiseBucketView?
    ) {
        val isEmpty: Boolean
            get() = (ctx2 == null || ctx2.isEmpty) &&
                (ctx1 == null || ctx1.isEmpty) &&
                (global == null || global.isEmpty)
    }

    private data class PairwiseBucketRollback(
        val oldEdges: Map<PairEdgeKey, PairwiseEdge?>,
        val oldSuppression: PairwiseSuppression?
    )

    private data class PairwiseUndo(
        val key: String,
        val ctx2Hash: String?,
        val ctx1Hash: String?,
        val word: String,
        val globalRollback: PairwiseBucketRollback,
        val ctx2Rollback: PairwiseBucketRollback?,
        val ctx1Rollback: PairwiseBucketRollback?
    )

    private data class Undo(
        val key: String,
        val ctxHash: String?,
        val commitWord: String,
        val commitTime: Long,
        val hasPickUpdate: Boolean,
        val oldGlobal: Pick?,
        val oldCtx: Pick?,
        val oldGlobalPenalty: Penalty?,
        val oldCtxPenalty: Penalty?,
        val pick: Pick?,
        val pairwiseUndo: PairwiseUndo?,
        val wordHanziLen: Int,
        var remaining: String,
        var lastDeleteTime: Long? = null
    )

    private var undo: Undo? = null
    private var generation: Long = 0L
    private val data = linkedMapOf<String, MutableMap<String, Pick>>()
    private val contextData = linkedMapOf<ContextKey, MutableMap<String, Pick>>()
    private val penalties = linkedMapOf<PenaltyKey, Penalty>()
    private val pairwiseGlobal = linkedMapOf<String, MutablePairwiseBucket>()
    private val pairwiseContext = linkedMapOf<ContextKey, MutablePairwiseBucket>()
    private val pairwiseReadGlobal = ConcurrentHashMap<String, PairwiseBucketView>()
    private val pairwiseReadContext = ConcurrentHashMap<ContextKey, PairwiseBucketView>()

    internal fun currentTimeMillis(): Long = clock()

    /**
     * Lock-free 3-tier hierarchical backoff read (`2-char Hanzi tail -> 1-char Hanzi tail -> global`)
     * for hot-path pairwise ranking.
     */
    internal fun pairwiseBackoffBuckets(
        key: String,
        context: String? = null
    ): PairwiseBackoffBuckets {
        if (!isValidKey(key)) return PairwiseBackoffBuckets(null, null, null)
        val globalView = pairwiseReadGlobal[key]
        val ctx2Hash = pairwiseContext2Digest(context)
        val ctx1Hash = pairwiseContext1Digest(context)
        val ctx2View = if (ctx2Hash != null) pairwiseReadContext[ContextKey(key, ctx2Hash)] else null
        val ctx1View = if (ctx1Hash != null) pairwiseReadContext[ContextKey(key, ctx1Hash)] else null
        return PairwiseBackoffBuckets(ctx2 = ctx2View, ctx1 = ctx1View, global = globalView)
    }

    /** Lock-free read of global and best-matching context pairwise preference buckets for hot-path ranking. */
    internal fun pairwiseBuckets(
        key: String,
        context: String? = null
    ): Pair<PairwiseBucketView?, PairwiseBucketView?> {
        val backoff = pairwiseBackoffBuckets(key, context)
        val ctxView = backoff.ctx2 ?: backoff.ctx1
        if (backoff.global == null && ctxView == null) return null to null
        return backoff.global to ctxView
    }

    @Synchronized fun best(key: String, context: String? = null): Pick? {
        if (!isValidKey(key)) return null
        val now = clock()
        val ctxHash = contextDigest(context)
        if (ctxHash != null) {
            val ctxBucket = contextData[ContextKey(key, ctxHash)]
            val ctxItem = bestPickIn(ctxBucket, now)
            if (ctxItem != null) {
                val ctxWeight = ctxItem.weight(now)
                if (ctxWeight >= RECALL_THRESHOLD) {
                    val globalSame = data[key]?.get(ctxItem.word)?.weight(now) ?: 0.0
                    val combined = (ctxWeight + globalSame * CONTEXT_GLOBAL_AGREEMENT_BONUS)
                        .coerceAtMost(MAX_STRENGTH)
                    return ctxItem.copy(strength = combined, time = now)
                }
            }
        }
        val item = bestPickIn(data[key], now) ?: return null
        val weight = item.weight(now)
        return if (weight < RECALL_THRESHOLD) null else item.copy(strength = weight, time = now)
    }

    @Synchronized fun record(key: String, word: String, rank: Int, context: String? = null) {
        recordInternal(
            key = key,
            word = word,
            rank = rank,
            context = context,
            recordPick = true,
            pairwiseLosers = emptyList(),
            displayedRank = rank,
            explicitBehindPick = false,
            isPersonalWord = false,
            enablePairwise = false
        )
    }

    /**
     * Atomically records a 14-key Xiaohe selection (optional [Pick] + online pairwise preferences)
     * under a single unified undo record and single persistence flush.
     */
    @Synchronized internal fun recordFlypy14Selection(
        key: String,
        word: String,
        rank: Int,
        context: String? = null,
        recordPick: Boolean,
        losers: List<String>,
        displayedRank: Int,
        explicitBehindPick: Boolean,
        isPersonalWord: Boolean = false
    ) {
        recordInternal(
            key = key,
            word = word,
            rank = rank,
            context = context,
            recordPick = recordPick,
            pairwiseLosers = losers,
            displayedRank = displayedRank,
            explicitBehindPick = explicitBehindPick,
            isPersonalWord = isPersonalWord,
            enablePairwise = true
        )
    }

    @Synchronized internal fun recordPairwise(
        key: String,
        word: String,
        losers: List<String>,
        displayedRank: Int,
        explicitBehindPick: Boolean,
        context: String? = null,
        isPersonalWord: Boolean = false
    ) {
        recordInternal(
            key = key,
            word = word,
            rank = displayedRank.coerceIn(0, MAX_RANK),
            context = context,
            recordPick = false,
            pairwiseLosers = losers,
            displayedRank = displayedRank,
            explicitBehindPick = explicitBehindPick,
            isPersonalWord = isPersonalWord,
            enablePairwise = true
        )
    }

    private fun recordInternal(
        key: String,
        word: String,
        rank: Int,
        context: String?,
        recordPick: Boolean,
        pairwiseLosers: List<String>,
        displayedRank: Int,
        explicitBehindPick: Boolean,
        isPersonalWord: Boolean,
        enablePairwise: Boolean
    ) {
        undo = null
        if (!isValidKey(key) || rank !in 0..MAX_RANK) return
        val wordLen = validatedHanziLength(word) ?: return
        if (ExternalLexiconParser.detectPrivacyReason("", word) != null) return
        val now = clock()
        val ctxHash = contextDigest(context)

        var oldGlobal: Pick? = null
        var oldCtx: Pick? = null
        var oldGlobalPenalty: Penalty? = null
        var oldCtxPenalty: Penalty? = null
        var primaryPick: Pick? = null

        if (recordPick) {
            val baseGain = gainForRank(rank)

            // Update global bucket (full gain when context-free; tempered gain when contextual
            // so one contextual pick does not hijack unrelated contexts while repeated/deep picks still transfer).
            val globalPenaltyKey = PenaltyKey(key, null, word)
            oldGlobalPenalty = consumeActivePenalty(globalPenaltyKey, now)
            val globalBaseGain = if (ctxHash == null) baseGain else baseGain * CONTEXT_TO_GLOBAL_SHARE
            val globalGain = applyPenaltyToGain(globalBaseGain, oldGlobalPenalty, now)
            val globalBucket = data.remove(key) ?: linkedMapOf()
            oldGlobal = globalBucket[word]
            val globalPick = Pick(
                word = word,
                strength = ((oldGlobal?.weight(now) ?: 0.0) + globalGain).coerceAtMost(MAX_STRENGTH),
                rank = rank,
                time = now
            )
            globalBucket[word] = globalPick
            evictBucketOverflow(globalBucket, MAX_WORDS_PER_KEY, now, protectedWord = word)
            data[key] = globalBucket
            if (data.size > MAX_GLOBAL_KEYS) data.remove(data.keys.first())

            primaryPick = globalPick
            if (ctxHash != null) {
                val ck = ContextKey(key, ctxHash)
                val ctxPenaltyKey = PenaltyKey(key, ctxHash, word)
                oldCtxPenalty = consumeActivePenalty(ctxPenaltyKey, now)
                val ctxGain = applyPenaltyToGain(baseGain, oldCtxPenalty, now)
                val ctxBucket = contextData.remove(ck) ?: linkedMapOf()
                oldCtx = ctxBucket[word]
                val ctxPick = Pick(
                    word = word,
                    strength = ((oldCtx?.weight(now) ?: 0.0) + ctxGain).coerceAtMost(MAX_STRENGTH),
                    rank = rank,
                    time = now
                )
                ctxBucket[word] = ctxPick
                evictBucketOverflow(ctxBucket, MAX_WORDS_PER_CONTEXT, now, protectedWord = word)
                contextData[ck] = ctxBucket
                if (contextData.size > MAX_CONTEXT_KEYS) contextData.remove(contextData.keys.first())
                primaryPick = ctxPick
            }

            if (wordLen >= LONG_PHRASE_MIN_LENGTH) {
                enforceLongPhraseLimit(now, protectedKey = key, protectedCtxHash = ctxHash, protectedWord = word)
            }
        }

        val pairwiseCtx2Hash = if (enablePairwise) pairwiseContext2Digest(context) else null
        val pairwiseCtx1Hash = if (enablePairwise) pairwiseContext1Digest(context) else null
        val pairwiseUndo = if (enablePairwise) {
            recordPairwiseInternal(
                key = key,
                ctx2Hash = pairwiseCtx2Hash,
                ctx1Hash = pairwiseCtx1Hash,
                winner = word,
                rawLosers = pairwiseLosers,
                displayedRank = displayedRank,
                explicitBehindPick = explicitBehindPick,
                isPersonalWord = isPersonalWord,
                now = now
            )
        } else {
            null
        }

        if (!recordPick && pairwiseUndo == null) return

        val didMutate = recordPick ||
            (pairwiseUndo != null && (pairwiseUndo.globalRollback.oldEdges.isNotEmpty() ||
                pairwiseUndo.globalRollback.oldSuppression != null ||
                pairwiseUndo.ctx2Rollback?.oldEdges?.isNotEmpty() == true ||
                pairwiseUndo.ctx2Rollback?.oldSuppression != null ||
                pairwiseUndo.ctx1Rollback?.oldEdges?.isNotEmpty() == true ||
                pairwiseUndo.ctx1Rollback?.oldSuppression != null))

        undo = Undo(
            key = key,
            ctxHash = ctxHash,
            commitWord = word,
            commitTime = now,
            hasPickUpdate = recordPick,
            oldGlobal = oldGlobal,
            oldCtx = oldCtx,
            oldGlobalPenalty = oldGlobalPenalty,
            oldCtxPenalty = oldCtxPenalty,
            pick = primaryPick,
            pairwiseUndo = pairwiseUndo,
            wordHanziLen = wordLen,
            remaining = word
        )
        if (didMutate) {
            generation++
            changed()
        }
    }

    @Synchronized fun cancelUndo() {
        undo = null
    }

    @Synchronized fun deleted(suffix: String) {
        val u = undo ?: return
        val now = clock()
        val elapsedFromCommit = now - u.commitTime
        val maxTotalWindow = maxOf(UNDO_WINDOW_MS, u.wordHanziLen * UNDO_PER_CHAR_MS)
        val withinWindow = if (u.lastDeleteTime == null) {
            elapsedFromCommit in 0L..UNDO_WINDOW_MS
        } else {
            val gap = now - u.lastDeleteTime!!
            elapsedFromCommit in 0L..maxTotalWindow && gap in 0L..UNDO_STEP_GAP_MS
        }
        if (!withinWindow || suffix.isEmpty() || !u.remaining.endsWith(suffix)) {
            undo = null
            return
        }
        u.remaining = u.remaining.dropLast(suffix.length)
        u.lastDeleteTime = now
        if (u.remaining.isNotEmpty()) return

        undo = null
        if (u.hasPickUpdate) {
            rollbackBucket(
                map = data,
                bucketKey = u.key,
                word = u.commitWord,
                old = u.oldGlobal,
                oldPenalty = u.oldGlobalPenalty,
                penaltyKey = PenaltyKey(u.key, null, u.commitWord),
                now = now
            )
            if (u.ctxHash != null) {
                val ck = ContextKey(u.key, u.ctxHash)
                rollbackBucket(
                    map = contextData,
                    bucketKey = ck,
                    word = u.commitWord,
                    old = u.oldCtx,
                    oldPenalty = u.oldCtxPenalty,
                    penaltyKey = PenaltyKey(u.key, u.ctxHash, u.commitWord),
                    now = now
                )
            }
        }
        u.pairwiseUndo?.let { pUndo ->
            rollbackPairwise(pUndo, now)
        }
        generation++
        changed()
    }

    @Synchronized fun clear() {
        undo = null
        data.clear()
        contextData.clear()
        penalties.clear()
        pairwiseGlobal.clear()
        pairwiseContext.clear()
        pairwiseReadGlobal.clear()
        pairwiseReadContext.clear()
        generation++
        changed()
    }

    @Synchronized fun snapshot(): List<Pair<String, Pick>> =
        data.flatMap { (key, words) -> words.values.map { key to it } }

    @Synchronized internal fun exportLines(): List<String> = buildSerializedLines(clock())

    @Synchronized private fun exportState(): Pair<Long, List<String>> =
        generation to buildSerializedLines(clock())

    @Synchronized fun restore(lines: Sequence<String>) {
        val now = clock()
        for (line in lines.take(MAX_RESTORE_LINES)) {
            if (line.isEmpty()) continue
            val parts = line.split('\t')
            when {
                // Legacy v1 & v2 global format: key \t word \t strength \t rank \t time
                parts.size == 5 -> {
                    val key = parts[0]
                    val word = parts[1]
                    val strength = parts[2].toDoubleOrNull() ?: continue
                    val rank = parts[3].toIntOrNull() ?: continue
                    val time = parts[4].toLongOrNull() ?: continue
                    if (!isValidKey(key) || !strength.isFinite() || strength !in 0.0..MAX_STRENGTH ||
                        rank !in 0..MAX_RANK
                    ) continue
                    val wordLen = validatedHanziLength(word) ?: continue
                    val pick = Pick(word, strength, rank, time)
                    if (pick.weight(now) < MIN_KEEP_WEIGHT) continue
                    val bucket = data.getOrPut(key) { linkedMapOf() }
                    bucket[word] = pick
                    evictBucketOverflow(bucket, MAX_WORDS_PER_KEY, now, protectedWord = word)
                    while (data.size > MAX_GLOBAL_KEYS) data.remove(data.keys.first())
                    if (wordLen >= LONG_PHRASE_MIN_LENGTH) {
                        enforceLongPhraseLimit(now, protectedKey = key, protectedCtxHash = null, protectedWord = word)
                    }
                }
                // Context-scoped format: C \t key \t ctxHash \t word \t strength \t rank \t time
                parts.size == 7 && parts[0] == ROW_CONTEXT -> {
                    val key = parts[1]
                    val ctxHash = parts[2]
                    val word = parts[3]
                    val strength = parts[4].toDoubleOrNull() ?: continue
                    val rank = parts[5].toIntOrNull() ?: continue
                    val time = parts[6].toLongOrNull() ?: continue
                    if (!isValidKey(key) || !isValidContextHash(ctxHash) ||
                        !strength.isFinite() || strength !in 0.0..MAX_STRENGTH ||
                        rank !in 0..MAX_RANK
                    ) continue
                    val wordLen = validatedHanziLength(word) ?: continue
                    val pick = Pick(word, strength, rank, time)
                    if (pick.weight(now) < MIN_KEEP_WEIGHT) continue
                    val ck = ContextKey(key, ctxHash)
                    val bucket = contextData.getOrPut(ck) { linkedMapOf() }
                    bucket[word] = pick
                    evictBucketOverflow(bucket, MAX_WORDS_PER_CONTEXT, now, protectedWord = word)
                    while (contextData.size > MAX_CONTEXT_KEYS) contextData.remove(contextData.keys.first())
                    if (wordLen >= LONG_PHRASE_MIN_LENGTH) {
                        enforceLongPhraseLimit(now, protectedKey = key, protectedCtxHash = ctxHash, protectedWord = word)
                    }
                }
                // Penalty format: P \t key \t ctxHashOrDash \t word \t amount \t time
                parts.size == 6 && parts[0] == ROW_PENALTY -> {
                    val key = parts[1]
                    val ctxField = parts[2]
                    val word = parts[3]
                    val amount = parts[4].toDoubleOrNull() ?: continue
                    val time = parts[5].toLongOrNull() ?: continue
                    val ctxHash = if (ctxField == NO_CONTEXT_TOKEN) null else ctxField
                    if (!isValidKey(key) || (ctxHash != null && !isValidContextHash(ctxHash)) ||
                        !amount.isFinite() || amount !in 0.0..MAX_PENALTY
                    ) continue
                    if (validatedHanziLength(word) == null) continue
                    val penalty = Penalty(amount, time)
                    if (penalty.weight(now) < MIN_PENALTY_KEEP) continue
                    penalties[PenaltyKey(key, ctxHash, word)] = penalty
                    while (penalties.size > MAX_PENALTIES) penalties.remove(penalties.keys.first())
                }
                // Pairwise edge format: W \t key \t ctxHashOrDash \t winner \t loser \t margin \t explicitCount \t isPersonal \t time
                parts.size == 9 && parts[0] == ROW_PAIRWISE -> {
                    val key = parts[1]
                    val ctxField = parts[2]
                    val winner = parts[3]
                    val loser = parts[4]
                    val margin = parts[5].toDoubleOrNull() ?: continue
                    val explicitCount = parts[6].toIntOrNull() ?: continue
                    val personalFlag = parts[7]
                    val time = parts[8].toLongOrNull() ?: continue
                    val ctxHash = if (ctxField == NO_CONTEXT_TOKEN) null else ctxField
                    val isPersonal = when (personalFlag) {
                        "1" -> true
                        "0" -> false
                        else -> continue
                    }
                    if (!isValidKey(key) || (ctxHash != null && !isValidContextHash(ctxHash)) ||
                        winner == loser ||
                        !margin.isFinite() || margin !in 0.0..MAX_PAIRWISE_MARGIN ||
                        explicitCount !in 0..MAX_PAIRWISE_EXPLICIT_COUNT
                    ) continue
                    if (validatedHanziLength(winner) == null || validatedHanziLength(loser) == null) continue
                    if (ExternalLexiconParser.detectPrivacyReason("", winner) != null ||
                        ExternalLexiconParser.detectPrivacyReason("", loser) != null
                    ) continue
                    val edge = PairwiseEdge(
                        winner = winner,
                        loser = loser,
                        margin = margin,
                        explicitCount = explicitCount,
                        isPersonal = isPersonal,
                        time = time
                    )
                    if (edge.decayedMargin(now) < MIN_PAIRWISE_KEEP_MARGIN) continue
                    val edgeKey = PairEdgeKey(winner, loser)
                    if (ctxHash == null) {
                        val bucket = pairwiseGlobal.getOrPut(key) { MutablePairwiseBucket() }
                        bucket.edges.remove(PairEdgeKey(loser, winner))
                        bucket.edges[edgeKey] = edge
                        evictPairwiseEdges(bucket, MAX_PAIRWISE_EDGES_PER_GLOBAL_BUCKET, now, protected = edgeKey)
                        while (pairwiseGlobal.size > MAX_PAIRWISE_GLOBAL_KEYS) {
                            pairwiseGlobal.remove(pairwiseGlobal.keys.first())
                        }
                    } else {
                        val ck = ContextKey(key, ctxHash)
                        val bucket = pairwiseContext.getOrPut(ck) { MutablePairwiseBucket() }
                        bucket.edges.remove(PairEdgeKey(loser, winner))
                        bucket.edges[edgeKey] = edge
                        evictPairwiseEdges(bucket, MAX_PAIRWISE_EDGES_PER_CONTEXT_BUCKET, now, protected = edgeKey)
                        while (pairwiseContext.size > MAX_PAIRWISE_CONTEXT_KEYS) {
                            pairwiseContext.remove(pairwiseContext.keys.first())
                        }
                    }
                }
                // Pairwise suppression format: S \t key \t ctxHashOrDash \t word \t amount \t time
                parts.size == 6 && parts[0] == ROW_SUPPRESS -> {
                    val key = parts[1]
                    val ctxField = parts[2]
                    val word = parts[3]
                    val amount = parts[4].toDoubleOrNull() ?: continue
                    val time = parts[5].toLongOrNull() ?: continue
                    val ctxHash = if (ctxField == NO_CONTEXT_TOKEN) null else ctxField
                    if (!isValidKey(key) || (ctxHash != null && !isValidContextHash(ctxHash)) ||
                        !amount.isFinite() || amount !in 0.0..MAX_PAIRWISE_SUPPRESSION
                    ) continue
                    if (validatedHanziLength(word) == null) continue
                    if (ExternalLexiconParser.detectPrivacyReason("", word) != null) continue
                    val sup = PairwiseSuppression(word = word, amount = amount, time = time)
                    if (sup.decayedAmount(now) < MIN_PAIRWISE_SUPPRESSION_KEEP) continue
                    if (ctxHash == null) {
                        val bucket = pairwiseGlobal.getOrPut(key) { MutablePairwiseBucket() }
                        bucket.suppressions[word] = sup
                        evictPairwiseSuppressions(bucket, MAX_PAIRWISE_SUPPRESSIONS_PER_BUCKET, now, protectedWord = word)
                        while (pairwiseGlobal.size > MAX_PAIRWISE_GLOBAL_KEYS) {
                            pairwiseGlobal.remove(pairwiseGlobal.keys.first())
                        }
                    } else {
                        val ck = ContextKey(key, ctxHash)
                        val bucket = pairwiseContext.getOrPut(ck) { MutablePairwiseBucket() }
                        bucket.suppressions[word] = sup
                        evictPairwiseSuppressions(bucket, MAX_PAIRWISE_SUPPRESSIONS_PER_BUCKET, now, protectedWord = word)
                        while (pairwiseContext.size > MAX_PAIRWISE_CONTEXT_KEYS) {
                            pairwiseContext.remove(pairwiseContext.keys.first())
                        }
                    }
                }
            }
        }
        rebuildPairwiseReadMirrors()
    }

    private fun buildSerializedLines(now: Long): List<String> {
        val rows = ArrayList<String>(
            data.size + contextData.size + penalties.size + pairwiseGlobal.size * 2 + pairwiseContext.size * 2
        )
        for ((key, words) in data) {
            for (p in words.values) {
                if (p.weight(now) >= MIN_KEEP_WEIGHT) {
                    rows.add("$key\t${p.word}\t${p.strength}\t${p.rank}\t${p.time}")
                }
            }
        }
        for ((ck, words) in contextData) {
            for (p in words.values) {
                if (p.weight(now) >= MIN_KEEP_WEIGHT) {
                    rows.add("$ROW_CONTEXT\t${ck.key}\t${ck.ctxHash}\t${p.word}\t${p.strength}\t${p.rank}\t${p.time}")
                }
            }
        }
        for ((pk, penalty) in penalties) {
            if (penalty.weight(now) >= MIN_PENALTY_KEEP) {
                val ctxField = pk.ctxHash ?: NO_CONTEXT_TOKEN
                rows.add("$ROW_PENALTY\t${pk.key}\t$ctxField\t${pk.word}\t${penalty.amount}\t${penalty.time}")
            }
        }
        for ((key, bucket) in pairwiseGlobal) {
            appendSerializedPairwiseBucket(rows, key, NO_CONTEXT_TOKEN, bucket, now)
        }
        for ((ck, bucket) in pairwiseContext) {
            appendSerializedPairwiseBucket(rows, ck.key, ck.ctxHash, bucket, now)
        }
        return rows
    }

    private fun appendSerializedPairwiseBucket(
        rows: MutableList<String>,
        key: String,
        ctxField: String,
        bucket: MutablePairwiseBucket,
        now: Long
    ) {
        for (edge in bucket.edges.values) {
            if (edge.decayedMargin(now) >= MIN_PAIRWISE_KEEP_MARGIN) {
                val personalFlag = if (edge.isPersonal) "1" else "0"
                rows.add(
                    "$ROW_PAIRWISE\t$key\t$ctxField\t${edge.winner}\t${edge.loser}\t" +
                        "${edge.margin}\t${edge.explicitCount}\t$personalFlag\t${edge.time}"
                )
            }
        }
        for (sup in bucket.suppressions.values) {
            if (sup.decayedAmount(now) >= MIN_PAIRWISE_SUPPRESSION_KEEP) {
                rows.add("$ROW_SUPPRESS\t$key\t$ctxField\t${sup.word}\t${sup.amount}\t${sup.time}")
            }
        }
    }

    private fun recordPairwiseInternal(
        key: String,
        ctx2Hash: String?,
        ctx1Hash: String?,
        winner: String,
        rawLosers: List<String>,
        displayedRank: Int,
        explicitBehindPick: Boolean,
        isPersonalWord: Boolean,
        now: Long
    ): PairwiseUndo {
        val validLosers = ArrayList<String>(rawLosers.size.coerceAtMost(MAX_PAIRWISE_LOSERS_PER_PICK))
        val seenLosers = HashSet<String>(rawLosers.size + 2)
        for (loser in rawLosers) {
            if (loser == winner || !seenLosers.add(loser)) continue
            if (validatedHanziLength(loser) == null) continue
            if (ExternalLexiconParser.detectPrivacyReason("", loser) != null) continue
            validLosers.add(loser)
            if (validLosers.size >= MAX_PAIRWISE_LOSERS_PER_PICK) break
        }

        val baseStep = pairwiseStepGain(
            displayedRank = displayedRank,
            explicitBehindPick = explicitBehindPick,
            isPersonalWord = isPersonalWord
        )
        val hasAnyCtx = ctx2Hash != null || ctx1Hash != null
        val globalStep = if (!hasAnyCtx) baseStep else baseStep * PAIRWISE_CONTEXT_TO_GLOBAL_SHARE

        val globalRollback = updatePairwiseBucket(
            map = pairwiseGlobal,
            readMirror = pairwiseReadGlobal,
            bucketKey = key,
            maxKeys = MAX_PAIRWISE_GLOBAL_KEYS,
            maxEdges = MAX_PAIRWISE_EDGES_PER_GLOBAL_BUCKET,
            winner = winner,
            losers = validLosers,
            step = globalStep,
            explicitBehindPick = explicitBehindPick,
            weakSignalCapOverride = null,
            isPersonalWord = isPersonalWord,
            now = now
        )
        val ctx2Rollback = if (ctx2Hash != null) {
            val ck = ContextKey(key, ctx2Hash)
            updatePairwiseBucket(
                map = pairwiseContext,
                readMirror = pairwiseReadContext,
                bucketKey = ck,
                maxKeys = MAX_PAIRWISE_CONTEXT_KEYS,
                maxEdges = MAX_PAIRWISE_EDGES_PER_CONTEXT_BUCKET,
                winner = winner,
                losers = validLosers,
                step = baseStep,
                explicitBehindPick = explicitBehindPick,
                weakSignalCapOverride = null,
                isPersonalWord = isPersonalWord,
                now = now
            )
        } else {
            null
        }
        val ctx1Rollback = if (ctx1Hash != null) {
            val ck = ContextKey(key, ctx1Hash)
            val ctx1Step = if (ctx2Hash != null) baseStep * PAIRWISE_CTX1_SHARE else baseStep
            updatePairwiseBucket(
                map = pairwiseContext,
                readMirror = pairwiseReadContext,
                bucketKey = ck,
                maxKeys = MAX_PAIRWISE_CONTEXT_KEYS,
                maxEdges = MAX_PAIRWISE_EDGES_PER_CONTEXT_BUCKET,
                winner = winner,
                losers = validLosers,
                step = ctx1Step,
                explicitBehindPick = explicitBehindPick,
                weakSignalCapOverride = null,
                isPersonalWord = isPersonalWord,
                now = now
            )
        } else {
            null
        }
        return PairwiseUndo(
            key = key,
            ctx2Hash = ctx2Hash,
            ctx1Hash = ctx1Hash,
            word = winner,
            globalRollback = globalRollback,
            ctx2Rollback = ctx2Rollback,
            ctx1Rollback = ctx1Rollback
        )
    }

    private fun <K> updatePairwiseBucket(
        map: LinkedHashMap<K, MutablePairwiseBucket>,
        readMirror: ConcurrentHashMap<K, PairwiseBucketView>,
        bucketKey: K,
        maxKeys: Int,
        maxEdges: Int,
        winner: String,
        losers: List<String>,
        step: Double,
        explicitBehindPick: Boolean,
        weakSignalCapOverride: Double?,
        isPersonalWord: Boolean,
        now: Long
    ): PairwiseBucketRollback {
        val bucket = map.remove(bucketKey) ?: MutablePairwiseBucket()
        val oldEdges = LinkedHashMap<PairEdgeKey, PairwiseEdge?>(losers.size * 2)

        val existingSup = bucket.suppressions[winner]
        val oldActiveSup = existingSup?.takeIf { it.decayedAmount(now) >= MIN_PAIRWISE_SUPPRESSION_KEEP }
        var effectiveStep = step
        if (existingSup != null && explicitBehindPick) {
            bucket.suppressions.remove(winner)
            if (oldActiveSup != null) {
                val supVal = oldActiveSup.decayedAmount(now)
                effectiveStep = (step - supVal * 0.35).coerceAtLeast(step * MIN_RECOVERY_GAIN_RATIO)
            }
        }

        for (loser in losers) {
            val fwdKey = PairEdgeKey(winner, loser)
            val revKey = PairEdgeKey(loser, winner)
            if (fwdKey !in oldEdges) oldEdges[fwdKey] = bucket.edges[fwdKey]
            if (revKey !in oldEdges) oldEdges[revKey] = bucket.edges[revKey]

            val existingFwd = bucket.edges[fwdKey]
            val existingRev = bucket.edges[revKey]
            val revDecayed = existingRev?.decayedMargin(now) ?: 0.0
            val fwdDecayed = existingFwd?.decayedMargin(now) ?: 0.0

            if (revDecayed >= MIN_PAIRWISE_KEEP_MARGIN && existingRev != null) {
                if (explicitBehindPick) {
                    val remainingOpp = revDecayed - effectiveStep
                    if (remainingOpp >= MIN_PAIRWISE_KEEP_MARGIN) {
                        bucket.edges[revKey] = existingRev.copy(
                            margin = remainingOpp,
                            explicitCount = (existingRev.explicitCount - 1).coerceAtLeast(0),
                            time = now
                        )
                    } else {
                        bucket.edges.remove(revKey)
                        val flippedMargin = (effectiveStep - revDecayed * 0.5)
                            .coerceIn(effectiveStep * 0.5, MAX_PAIRWISE_MARGIN)
                        bucket.edges[fwdKey] = PairwiseEdge(
                            winner = winner,
                            loser = loser,
                            margin = flippedMargin,
                            explicitCount = 1,
                            isPersonal = isPersonalWord,
                            time = now
                        )
                    }
                } else {
                    // Weak top-1 / space acceptance only nudges down an opposing edge slightly
                    // and never overturns an explicit preference by itself.
                    val reducedOpp = (revDecayed - effectiveStep * 0.5).coerceAtLeast(0.0)
                    if (reducedOpp >= MIN_PAIRWISE_KEEP_MARGIN) {
                        bucket.edges[revKey] = existingRev.copy(margin = reducedOpp, time = now)
                    } else if (existingRev.explicitCount == 0) {
                        bucket.edges.remove(revKey)
                    } else {
                        bucket.edges[revKey] = existingRev.copy(margin = MIN_PAIRWISE_KEEP_MARGIN, time = now)
                    }
                }
            } else {
                bucket.edges.remove(revKey)
                val prevExplicit = existingFwd?.explicitCount ?: 0
                val prevPersonal = existingFwd?.isPersonal ?: false
                if (explicitBehindPick) {
                    val nextMargin = (fwdDecayed + effectiveStep).coerceAtMost(MAX_PAIRWISE_MARGIN)
                    bucket.edges[fwdKey] = PairwiseEdge(
                        winner = winner,
                        loser = loser,
                        margin = nextMargin,
                        explicitCount = (prevExplicit + 1).coerceAtMost(MAX_PAIRWISE_EXPLICIT_COUNT),
                        isPersonal = prevPersonal || isPersonalWord,
                        time = now
                    )
                } else {
                    if (prevExplicit > 0) {
                        // Gentle refresh for an already-learned explicit preference.
                        val nextMargin = (fwdDecayed + effectiveStep).coerceAtMost(MAX_PAIRWISE_MARGIN)
                        bucket.edges[fwdKey] = PairwiseEdge(
                            winner = winner,
                            loser = loser,
                            margin = nextMargin,
                            explicitCount = prevExplicit,
                            isPersonal = prevPersonal || isPersonalWord,
                            time = now
                        )
                    } else {
                        // Repeated space acceptance or contextual-to-global transfer has diminishing
                        // returns and a strict low ceiling so it cannot rewrite top-1 by itself.
                        val spaceCap = weakSignalCapOverride ?: if (isPersonalWord || prevPersonal) {
                            MAX_SPACE_ONLY_PERSONAL_MARGIN
                        } else {
                            MAX_SPACE_ONLY_MARGIN
                        }
                        if (fwdDecayed < spaceCap) {
                            val headroom = ((spaceCap - fwdDecayed) / spaceCap).coerceIn(0.0, 1.0)
                            val delta = effectiveStep * headroom
                            val nextMargin = (fwdDecayed + delta).coerceAtMost(spaceCap)
                            if (nextMargin >= MIN_PAIRWISE_KEEP_MARGIN) {
                                bucket.edges[fwdKey] = PairwiseEdge(
                                    winner = winner,
                                    loser = loser,
                                    margin = nextMargin,
                                    explicitCount = 0,
                                    isPersonal = prevPersonal || isPersonalWord,
                                    time = now
                                )
                            }
                        } else if (existingFwd != null) {
                            bucket.edges[fwdKey] = existingFwd.copy(
                                margin = fwdDecayed.coerceAtMost(spaceCap),
                                time = now
                            )
                        }
                    }
                }
            }
            evictPairwiseEdges(bucket, maxEdges, now, protected = fwdKey)
        }

        if (bucket.isEmpty) {
            readMirror.remove(bucketKey)
        } else {
            map[bucketKey] = bucket
            readMirror[bucketKey] = bucket.toView()
            while (map.size > maxKeys) {
                val evictedKey = map.keys.first()
                map.remove(evictedKey)
                readMirror.remove(evictedKey)
            }
        }
        return PairwiseBucketRollback(oldEdges = oldEdges, oldSuppression = oldActiveSup)
    }

    private fun rollbackPairwise(pUndo: PairwiseUndo, now: Long) {
        val hasAnyCtx = pUndo.ctx2Hash != null || pUndo.ctx1Hash != null
        rollbackPairwiseBucket(
            map = pairwiseGlobal,
            readMirror = pairwiseReadGlobal,
            bucketKey = pUndo.key,
            maxKeys = MAX_PAIRWISE_GLOBAL_KEYS,
            word = pUndo.word,
            rollback = pUndo.globalRollback,
            suppressionStep = if (hasAnyCtx) PAIRWISE_SUPPRESSION_STEP * PAIRWISE_CONTEXT_TO_GLOBAL_SHARE else PAIRWISE_SUPPRESSION_STEP,
            demoteOutgoing = true,
            now = now
        )
        if (pUndo.ctx2Hash != null && pUndo.ctx2Rollback != null) {
            rollbackPairwiseBucket(
                map = pairwiseContext,
                readMirror = pairwiseReadContext,
                bucketKey = ContextKey(pUndo.key, pUndo.ctx2Hash),
                maxKeys = MAX_PAIRWISE_CONTEXT_KEYS,
                word = pUndo.word,
                rollback = pUndo.ctx2Rollback,
                suppressionStep = PAIRWISE_SUPPRESSION_STEP,
                demoteOutgoing = true,
                now = now
            )
        }
        if (pUndo.ctx1Hash != null && pUndo.ctx1Rollback != null) {
            val ctx1SupStep = if (pUndo.ctx2Hash != null) {
                PAIRWISE_SUPPRESSION_STEP * PAIRWISE_CTX1_SHARE
            } else {
                PAIRWISE_SUPPRESSION_STEP
            }
            rollbackPairwiseBucket(
                map = pairwiseContext,
                readMirror = pairwiseReadContext,
                bucketKey = ContextKey(pUndo.key, pUndo.ctx1Hash),
                maxKeys = MAX_PAIRWISE_CONTEXT_KEYS,
                word = pUndo.word,
                rollback = pUndo.ctx1Rollback,
                suppressionStep = ctx1SupStep,
                demoteOutgoing = true,
                now = now
            )
        }
    }

    private fun <K> rollbackPairwiseBucket(
        map: LinkedHashMap<K, MutablePairwiseBucket>,
        readMirror: ConcurrentHashMap<K, PairwiseBucketView>,
        bucketKey: K,
        maxKeys: Int,
        word: String,
        rollback: PairwiseBucketRollback,
        suppressionStep: Double,
        demoteOutgoing: Boolean,
        now: Long
    ) {
        val bucket = map.remove(bucketKey) ?: MutablePairwiseBucket()
        // 1. Restore exact pre-commit edge states.
        for ((edgeKey, oldEdge) in rollback.oldEdges) {
            if (oldEdge != null) {
                bucket.edges[edgeKey] = oldEdge
            } else {
                bucket.edges.remove(edgeKey)
            }
        }
        // 2. Demote any remaining outgoing win edges of the mistakenly committed word.
        if (demoteOutgoing) {
            val outgoingToUpdate = bucket.edges.entries.mapNotNull { entry ->
                if (entry.key.winner == word) entry.key to entry.value else null
            }
            for ((edgeKey, edge) in outgoingToUpdate) {
                val demotedMargin = (edge.decayedMargin(now) - PAIRWISE_UNDO_EDGE_DEMOTION).coerceAtLeast(0.0)
                if (demotedMargin >= MIN_PAIRWISE_KEEP_MARGIN) {
                    bucket.edges[edgeKey] = edge.copy(
                        margin = demotedMargin,
                        explicitCount = (edge.explicitCount - 1).coerceAtLeast(0),
                        time = now
                    )
                } else {
                    bucket.edges.remove(edgeKey)
                }
            }
        }
        // 3. Apply decaying mis-selection suppression to the mistakenly committed word.
        if (suppressionStep > 0.0) {
            val priorSup = rollback.oldSuppression?.decayedAmount(now)
                ?: bucket.suppressions[word]?.decayedAmount(now)
                ?: 0.0
            val nextSup = (priorSup + suppressionStep).coerceAtMost(MAX_PAIRWISE_SUPPRESSION)
            if (nextSup >= MIN_PAIRWISE_SUPPRESSION_KEEP) {
                bucket.suppressions[word] = PairwiseSuppression(word = word, amount = nextSup, time = now)
                evictPairwiseSuppressions(bucket, MAX_PAIRWISE_SUPPRESSIONS_PER_BUCKET, now, protectedWord = word)
            }
        }

        if (bucket.isEmpty) {
            readMirror.remove(bucketKey)
        } else {
            map[bucketKey] = bucket
            readMirror[bucketKey] = bucket.toView()
            while (map.size > maxKeys) {
                val evictedKey = map.keys.first()
                map.remove(evictedKey)
                readMirror.remove(evictedKey)
            }
        }
    }

    private fun evictPairwiseEdges(
        bucket: MutablePairwiseBucket,
        maxEdges: Int,
        now: Long,
        protected: PairEdgeKey
    ) {
        while (bucket.edges.size > maxEdges) {
            val victim = bucket.edges.entries
                .asSequence()
                .filter { it.key != protected }
                .minWithOrNull(
                    compareBy<Map.Entry<PairEdgeKey, PairwiseEdge>> {
                        val e = it.value
                        val personalRetention = if (e.isPersonal) PERSONAL_RETENTION_BONUS else 0.0
                        val explicitRetention = if (e.explicitCount > 0) EXPLICIT_RETENTION_BONUS else 0.0
                        e.decayedMargin(now) + personalRetention + explicitRetention
                    }.thenBy { it.value.time }
                ) ?: break
            bucket.edges.remove(victim.key)
        }
    }

    private fun evictPairwiseSuppressions(
        bucket: MutablePairwiseBucket,
        maxSuppressions: Int,
        now: Long,
        protectedWord: String
    ) {
        while (bucket.suppressions.size > maxSuppressions) {
            val victim = bucket.suppressions.values
                .asSequence()
                .filter { it.word != protectedWord }
                .minWithOrNull(compareBy<PairwiseSuppression> { it.decayedAmount(now) }.thenBy { it.time })
                ?: break
            bucket.suppressions.remove(victim.word)
        }
    }

    private fun rebuildPairwiseReadMirrors() {
        pairwiseReadGlobal.clear()
        for ((k, b) in pairwiseGlobal) {
            if (!b.isEmpty) pairwiseReadGlobal[k] = b.toView()
        }
        pairwiseReadContext.clear()
        for ((ck, b) in pairwiseContext) {
            if (!b.isEmpty) pairwiseReadContext[ck] = b.toView()
        }
    }

    private fun bestPickIn(bucket: Map<String, Pick>?, now: Long): Pick? {
        if (bucket.isNullOrEmpty()) return null
        var best: Pick? = null
        var bestWeight = -1.0
        for (item in bucket.values) {
            val w = item.weight(now)
            if (best == null || w > bestWeight || (w == bestWeight && item.time > best.time)) {
                best = item
                bestWeight = w
            }
        }
        return best
    }

    private fun evictBucketOverflow(
        bucket: MutableMap<String, Pick>,
        maxWords: Int,
        now: Long,
        protectedWord: String
    ) {
        while (bucket.size > maxWords) {
            val victim = bucket.values
                .asSequence()
                .filter { it.word != protectedWord }
                .minWithOrNull(compareBy<Pick> { it.weight(now) }.thenBy { it.time })
                ?: break
            bucket.remove(victim.word)
        }
    }

    private fun <K> rollbackBucket(
        map: MutableMap<K, MutableMap<String, Pick>>,
        bucketKey: K,
        word: String,
        old: Pick?,
        oldPenalty: Penalty?,
        penaltyKey: PenaltyKey,
        now: Long
    ) {
        val words = map[bucketKey]
        if (words != null) {
            if (old != null) {
                val demoted = (old.weight(now) - UNDO_DEMOTION).coerceAtLeast(0.0)
                if (demoted >= MIN_KEEP_WEIGHT) {
                    words[word] = old.copy(strength = demoted, time = now)
                } else {
                    words.remove(word)
                }
            } else {
                words.remove(word)
            }
            if (words.isEmpty()) map.remove(bucketKey)
        }
        if (old == null) {
            val prior = oldPenalty?.weight(now) ?: 0.0
            val nextAmount = (prior + UNDO_DEMOTION).coerceAtMost(MAX_PENALTY)
            penalties.remove(penaltyKey)
            penalties[penaltyKey] = Penalty(nextAmount, now)
            while (penalties.size > MAX_PENALTIES) penalties.remove(penalties.keys.first())
        }
    }

    private fun consumeActivePenalty(key: PenaltyKey, now: Long): Penalty? {
        val existing = penalties.remove(key) ?: return null
        return if (existing.weight(now) >= MIN_PENALTY_KEEP) existing else null
    }

    private fun applyPenaltyToGain(gain: Double, penalty: Penalty?, now: Long): Double {
        if (penalty == null) return gain
        val p = penalty.weight(now)
        if (p < MIN_PENALTY_KEEP) return gain
        return (gain - p).coerceAtLeast(gain * MIN_RECOVERY_GAIN_RATIO)
    }

    private fun enforceLongPhraseLimit(
        now: Long,
        protectedKey: String,
        protectedCtxHash: String?,
        protectedWord: String
    ) {
        var longCount = 0
        for (words in data.values) {
            for (word in words.keys) {
                if (LocalHanziPinyinConverter.hanziLength(word) >= LONG_PHRASE_MIN_LENGTH) longCount++
            }
        }
        for (words in contextData.values) {
            for (word in words.keys) {
                if (LocalHanziPinyinConverter.hanziLength(word) >= LONG_PHRASE_MIN_LENGTH) longCount++
            }
        }
        while (longCount > MAX_LONG_PHRASE_ENTRIES) {
            var victimGlobalKey: String? = null
            var victimCtxKey: ContextKey? = null
            var victimWord: String? = null
            var victimWeight = Double.MAX_VALUE
            var victimTime = Long.MAX_VALUE

            for ((k, words) in data) {
                for (p in words.values) {
                    if (LocalHanziPinyinConverter.hanziLength(p.word) < LONG_PHRASE_MIN_LENGTH) continue
                    if (k == protectedKey && p.word == protectedWord) continue
                    val w = p.weight(now)
                    if (w < victimWeight || (w == victimWeight && p.time < victimTime)) {
                        victimGlobalKey = k
                        victimCtxKey = null
                        victimWord = p.word
                        victimWeight = w
                        victimTime = p.time
                    }
                }
            }
            for ((ck, words) in contextData) {
                for (p in words.values) {
                    if (LocalHanziPinyinConverter.hanziLength(p.word) < LONG_PHRASE_MIN_LENGTH) continue
                    if (ck.key == protectedKey && ck.ctxHash == protectedCtxHash && p.word == protectedWord) continue
                    val w = p.weight(now)
                    if (w < victimWeight || (w == victimWeight && p.time < victimTime)) {
                        victimGlobalKey = null
                        victimCtxKey = ck
                        victimWord = p.word
                        victimWeight = w
                        victimTime = p.time
                    }
                }
            }
            val removeWord = victimWord ?: break
            if (victimGlobalKey != null) {
                val bucket = data[victimGlobalKey]
                bucket?.remove(removeWord)
                if (bucket != null && bucket.isEmpty()) data.remove(victimGlobalKey)
            } else if (victimCtxKey != null) {
                val bucket = contextData[victimCtxKey]
                bucket?.remove(removeWord)
                if (bucket != null && bucket.isEmpty()) contextData.remove(victimCtxKey)
            }
            longCount--
        }
    }

    companion object {
        internal const val FILE_NAME = "candidate-picks.tsv"
        private const val HALF_LIFE_MS = 2_592_000_000.0 // 30 days
        private const val PENALTY_HALF_LIFE_MS = 604_800_000.0 // 7 days
        private const val RECALL_THRESHOLD = 0.5
        private const val MIN_KEEP_WEIGHT = 0.1
        private const val MIN_PENALTY_KEEP = 0.05
        private const val MAX_STRENGTH = 6.0
        private const val MAX_PENALTY = 0.75
        private const val UNDO_DEMOTION = 0.25
        private const val MIN_RECOVERY_GAIN_RATIO = 0.5
        private const val CONTEXT_TO_GLOBAL_SHARE = 0.5
        private const val CONTEXT_GLOBAL_AGREEMENT_BONUS = 0.25
        private const val UNDO_WINDOW_MS = 5_000L
        private const val UNDO_STEP_GAP_MS = 2_500L
        private const val UNDO_PER_CHAR_MS = 1_000L
        private const val MAX_RANK = 100_000
        private const val MAX_KEY_LENGTH = 96
        internal const val MAX_WORD_LENGTH = 12
        private const val LONG_PHRASE_MIN_LENGTH = 5
        private const val MAX_CONTEXT_HANZI = 2
        private const val CONTEXT_HASH_HEX_LEN = 16
        internal const val MAX_GLOBAL_KEYS = 1024
        internal const val MAX_CONTEXT_KEYS = 2048
        internal const val MAX_WORDS_PER_KEY = 4
        internal const val MAX_WORDS_PER_CONTEXT = 4
        internal const val MAX_LONG_PHRASE_ENTRIES = 256
        private const val MAX_PENALTIES = 256
        private const val MAX_RESTORE_LINES = 32_768
        private const val ROW_CONTEXT = "C"
        private const val ROW_PENALTY = "P"
        private const val ROW_PAIRWISE = "W"
        private const val ROW_SUPPRESS = "S"
        private const val NO_CONTEXT_TOKEN = "-"
        private const val CONTEXT_HASH_DOMAIN = "TypeNeo:SelectionHistory:ctx:v1:"

        // Flypy14 online pairwise learning bounds & hyperparameters
        private const val PAIRWISE_HALF_LIFE_MS = 2_592_000_000.0 // 30 days
        internal const val MAX_PAIRWISE_MARGIN = 6.0
        internal const val MAX_PAIRWISE_SUPPRESSION = 2.4
        private const val MAX_SPACE_ONLY_MARGIN = 0.65
        private const val MAX_SPACE_ONLY_PERSONAL_MARGIN = 0.80
        private const val MAX_CONTEXT_TRANSFER_GLOBAL_MARGIN = 0.55
        private const val MIN_PAIRWISE_KEEP_MARGIN = 0.08
        private const val MIN_PAIRWISE_SUPPRESSION_KEEP = 0.05
        private const val PAIRWISE_CONTEXT_TO_GLOBAL_SHARE = 0.50
        private const val PAIRWISE_CTX1_SHARE = 0.75
        private const val PAIRWISE_CTX2_HASH_DOMAIN = "TypeNeo:SelectionHistory:p4ctx2:v2:"
        private const val PAIRWISE_CTX1_HASH_DOMAIN = "TypeNeo:SelectionHistory:p4ctx1:v2:"
        private const val PAIRWISE_SUPPRESSION_STEP = 0.85
        private const val PAIRWISE_UNDO_EDGE_DEMOTION = 0.75
        private const val PERSONAL_GAIN_MULTIPLIER = 1.45
        private const val PERSONAL_RETENTION_BONUS = 0.60
        private const val EXPLICIT_RETENTION_BONUS = 0.35
        private const val MAX_PAIRWISE_EXPLICIT_COUNT = 50
        internal const val MAX_PAIRWISE_LOSERS_PER_PICK = 4
        internal const val MAX_PAIRWISE_GLOBAL_KEYS = 512
        internal const val MAX_PAIRWISE_CONTEXT_KEYS = 1024
        internal const val MAX_PAIRWISE_EDGES_PER_GLOBAL_BUCKET = 16
        internal const val MAX_PAIRWISE_EDGES_PER_CONTEXT_BUCKET = 12
        private const val MAX_PAIRWISE_SUPPRESSIONS_PER_BUCKET = 6

        private fun pairwiseStepGain(
            displayedRank: Int,
            explicitBehindPick: Boolean,
            isPersonalWord: Boolean
        ): Double {
            if (!explicitBehindPick) {
                return if (isPersonalWord) 0.18 else 0.14
            }
            val base = when {
                displayedRank >= 6 -> 1.25
                displayedRank >= 3 -> 1.10
                else -> 1.00
            }
            return if (isPersonalWord) base * PERSONAL_GAIN_MULTIPLIER else base
        }

        private fun gainForRank(rank: Int): Double = when {
            rank >= 12 -> 1.45
            rank >= 3 -> 1.0
            rank > 0 -> 0.8
            else -> 0.35
        }

        private fun isValidKey(key: String): Boolean {
            if (key.isEmpty() || key.length > MAX_KEY_LENGTH) return false
            for (ch in key) {
                if (ch == '\t' || ch == '\n' || ch == '\r' || ch.code < 0x20) return false
            }
            val colon = key.indexOf(':')
            if (colon == 0 || colon == key.length - 1) return false
            return true
        }

        private fun validatedHanziLength(word: String): Int? {
            if (word.isEmpty() || !LocalHanziPinyinConverter.isPureHanzi(word)) return null
            val len = LocalHanziPinyinConverter.hanziLength(word)
            return len.takeIf { it in 1..MAX_WORD_LENGTH }
        }

        private fun isValidContextHash(hash: String): Boolean {
            if (hash.length != CONTEXT_HASH_HEX_LEN) return false
            for (ch in hash) {
                if (ch !in '0'..'9' && ch !in 'a'..'f') return false
            }
            return true
        }

        internal fun contextDigest(context: String?): String? {
            if (context.isNullOrEmpty()) return null
            var end = context.length
            while (end > 0 && context[end - 1].isWhitespace()) end--
            if (end == 0) return null

            var start = end
            var count = 0
            while (start > 0 && count < MAX_CONTEXT_HANZI) {
                val cp = context.codePointBefore(start)
                if (!LocalHanziPinyinConverter.isHanziCodePoint(cp)) break
                start -= Character.charCount(cp)
                count++
            }
            if (count == 0) return null

            val tail = context.substring(start, end)
            val digest = MessageDigest.getInstance("SHA-256")
                .digest((CONTEXT_HASH_DOMAIN + tail).toByteArray(Charsets.UTF_8))
            val hex = CharArray(CONTEXT_HASH_HEX_LEN)
            val digits = "0123456789abcdef"
            for (i in 0 until (CONTEXT_HASH_HEX_LEN / 2)) {
                val v = digest[i].toInt() and 0xFF
                hex[i * 2] = digits[v ushr 4]
                hex[i * 2 + 1] = digits[v and 0x0F]
            }
            return String(hex)
        }

        private fun hashContextTail(domain: String, tail: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest((domain + tail).toByteArray(Charsets.UTF_8))
            val hex = CharArray(CONTEXT_HASH_HEX_LEN)
            val digits = "0123456789abcdef"
            for (i in 0 until (CONTEXT_HASH_HEX_LEN / 2)) {
                val v = digest[i].toInt() and 0xFF
                hex[i * 2] = digits[v ushr 4]
                hex[i * 2 + 1] = digits[v and 0x0F]
            }
            return String(hex)
        }

        private fun extractTrailingHanziForPairwise(context: String?, exactChars: Int): String? {
            if (context.isNullOrEmpty() || exactChars <= 0) return null
            var end = context.length
            while (end > 0) {
                val cp = context.codePointBefore(end)
                val charLen = Character.charCount(cp)
                val type = Character.getType(cp)
                val isSkippable = Character.isWhitespace(cp) ||
                    type == Character.CONNECTOR_PUNCTUATION.toInt() ||
                    type == Character.DASH_PUNCTUATION.toInt() ||
                    type == Character.START_PUNCTUATION.toInt() ||
                    type == Character.END_PUNCTUATION.toInt() ||
                    type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
                    type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
                    type == Character.OTHER_PUNCTUATION.toInt()
                if (!isSkippable) break
                end -= charLen
            }
            if (end == 0) return null

            var start = end
            var count = 0
            while (start > 0 && count < exactChars) {
                val cp = context.codePointBefore(start)
                if (!LocalHanziPinyinConverter.isHanziCodePoint(cp)) break
                start -= Character.charCount(cp)
                count++
            }
            return if (count == exactChars) context.substring(start, end) else null
        }

        /**
         * Tier-1 irreversible context digest for pairwise buckets (exact 2-char trailing Hanzi).
         * Plaintext context is never stored or persisted.
         */
        internal fun pairwiseContext2Digest(context: String?): String? {
            val tail = extractTrailingHanziForPairwise(context, exactChars = 2) ?: return null
            return hashContextTail(PAIRWISE_CTX2_HASH_DOMAIN, tail)
        }

        /**
         * Tier-2 irreversible context digest for pairwise buckets (exact 1-char trailing Hanzi).
         * Plaintext context is never stored or persisted.
         */
        internal fun pairwiseContext1Digest(context: String?): String? {
            val tail = extractTrailingHanziForPairwise(context, exactChars = 1) ?: return null
            return hashContextTail(PAIRWISE_CTX1_HASH_DOMAIN, tail)
        }

        /**
         * Most-specific irreversible Hanzi-tail context digest for pairwise buckets (`2-char -> 1-char`).
         */
        internal fun pairwiseContextDigest(context: String?): String? {
            return pairwiseContext2Digest(context) ?: pairwiseContext1Digest(context)
        }

        private fun persistAtomically(targetFile: File, tmpFile: File, bakFile: File, lines: List<String>) {
            if (lines.isEmpty()) {
                targetFile.delete()
                tmpFile.delete()
                bakFile.delete()
                return
            }
            targetFile.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            val output = FileOutputStream(tmpFile)
            try {
                output.bufferedWriter(Charsets.UTF_8).use { writer ->
                    for (line in lines) {
                        writer.appendLine(line)
                    }
                    writer.flush()
                    runCatching { output.fd.sync() }
                }
            } catch (failure: Exception) {
                tmpFile.delete()
                throw failure
            }
            if (!tmpFile.renameTo(targetFile)) {
                if (targetFile.exists()) {
                    bakFile.delete()
                    targetFile.renameTo(bakFile)
                }
                if (!tmpFile.renameTo(targetFile)) {
                    if (!targetFile.exists() && bakFile.exists()) {
                        bakFile.renameTo(targetFile)
                    }
                    tmpFile.delete()
                    throw IOException("Failed to commit ${targetFile.name}")
                }
            }
            bakFile.delete()
        }

        // Called on the application's IO dispatcher before the engine is made ready.
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        fun open(
            dir: File,
            scope: CoroutineScope,
            clock: () -> Long = System::currentTimeMillis
        ): SelectionHistory {
            val targetFile = File(dir, FILE_NAME)
            val tmpFile = File(dir, "$FILE_NAME.tmp")
            val bakFile = File(dir, "$FILE_NAME.bak")
            val serial = Dispatchers.IO.limitedParallelism(1)
            val writeScheduled = AtomicBoolean(false)
            var lastWrittenGen = 0L

            lateinit var history: SelectionHistory
            history = SelectionHistory(clock = clock) {
                if (writeScheduled.compareAndSet(false, true)) {
                    scope.launch(serial) {
                        writeScheduled.set(false)
                        val (gen, lines) = history.exportState()
                        if (gen > lastWrittenGen) {
                            runCatching {
                                persistAtomically(targetFile, tmpFile, bakFile, lines)
                                lastWrittenGen = gen
                            }
                        }
                    }
                }
            }
            val source = when {
                targetFile.isFile -> targetFile
                bakFile.isFile -> bakFile
                else -> null
            }
            if (source != null) {
                runCatching { source.bufferedReader(Charsets.UTF_8).useLines(history::restore) }
            }
            return history
        }
    }
}

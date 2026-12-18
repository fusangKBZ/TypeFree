package com.typefree.ime.ime.engine

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Latest-only asynchronous refinement coordinator for [RimeInputEngine].
 *
 * Design guarantees:
 * 1. Foreground keystrokes, backspaces, freezes, clears, paging, and mode switches never wait
 *    on or contend with any background neural inference lock.
 * 2. While a background task is running or queued, newer schedules overwrite the single
 *    [latestPending] slot and immediately complete any superseded future so stale inputs are
 *    dropped without running and Space/flush never stalls on obsolete work.
 * 3. Preserves the existing `((Runnable) -> Unit)` dispatcher contract for both production
 *    single-threaded executors and deterministic test queues.
 */
internal class NeuralRefinementCoordinator {

    private data class PendingJob(
        val generation: Long,
        val waveId: Long,
        val future: CompletableFuture<Unit>,
        val task: () -> Unit
    )

    private class DelayedSlot(
        val generation: Long,
        val future: CompletableFuture<Unit>,
        val dispatcher: (Runnable) -> Unit,
        val task: () -> Unit
    ) {
        var handle: Flypy14ScheduledTask? = null
        var promotedOrCancelled: Boolean = false
    }

    private val generation = AtomicLong(0L)
    private val nextWaveId = AtomicLong(0L)
    private val latestPending = AtomicReference<PendingJob?>(null)

    private val activeLock = Any()
    private var activeGeneration: Long = -1L
    private var activeFuture: CompletableFuture<Unit>? = null

    private val delayedLock = Any()
    private var delayedSlot: DelayedSlot? = null

    fun currentGeneration(): Long = generation.get()

    fun isCurrent(gen: Long): Boolean = generation.get() == gen

    fun hasDelayedPending(): Boolean = synchronized(delayedLock) {
        delayedSlot != null
    }

    /**
     * Advances the generation counter for a new input state, cancels any waiting coalesce timer,
     * and completes any superseded pending future while retaining the immediate pending slot so an
     * already-queued runner can be reused by the subsequent [schedule] without accumulating hollow tasks.
     */
    fun nextGeneration(): Long {
        val next = generation.incrementAndGet()
        cancelDelayed()
        latestPending.get()?.future?.complete(Unit)
        synchronized(activeLock) {
            activeGeneration = -1L
            activeFuture = null
        }
        return next
    }

    /**
     * Invalidates all delayed, queued, and in-flight jobs without blocking the caller, clearing
     * both delayed and pending slots so stale closures are released immediately.
     */
    fun invalidate(): Long {
        val next = generation.incrementAndGet()
        cancelDelayed()
        cancelPending()
        return next
    }

    fun schedule(
        gen: Long,
        dispatcher: (Runnable) -> Unit,
        delayMs: Long = 0L,
        delayedScheduler: Flypy14AdaptiveScheduler? = null,
        task: () -> Unit
    ) {
        if (!isCurrent(gen)) return
        cancelDelayed()
        if (!isCurrent(gen)) return
        val future = CompletableFuture<Unit>()
        synchronized(activeLock) {
            if (!isCurrent(gen)) {
                future.complete(Unit)
                return
            }
            activeGeneration = gen
            activeFuture = future
        }

        if (delayMs > 0L && delayedScheduler != null) {
            scheduleDelayed(gen, dispatcher, delayMs, delayedScheduler, future, task)
        } else {
            enqueueImmediate(gen, dispatcher, future, task)
        }
    }

    private fun scheduleDelayed(
        gen: Long,
        dispatcher: (Runnable) -> Unit,
        delayMs: Long,
        delayedScheduler: Flypy14AdaptiveScheduler,
        future: CompletableFuture<Unit>,
        task: () -> Unit
    ) {
        val slot = DelayedSlot(gen, future, dispatcher, task)
        val displaced: DelayedSlot?
        val displacedHandle: Flypy14ScheduledTask?
        synchronized(delayedLock) {
            if (!isCurrent(gen)) {
                future.complete(Unit)
                clearActiveIfMatches(future)
                return
            }
            displaced = delayedSlot
            if (displaced != null && !displaced.promotedOrCancelled) {
                displaced.promotedOrCancelled = true
                displacedHandle = displaced.handle
                displaced.handle = null
            } else {
                displacedHandle = null
            }
            delayedSlot = slot
        }
        displacedHandle?.cancel()
        displaced?.future?.complete(Unit)

        val handle = try {
            delayedScheduler.schedule(delayMs) {
                promoteDelayedSlot(slot)
            }
        } catch (_: Throwable) {
            val shouldFallback = synchronized(delayedLock) {
                if (delayedSlot === slot && !slot.promotedOrCancelled) {
                    slot.promotedOrCancelled = true
                    delayedSlot = null
                    true
                } else {
                    false
                }
            }
            if (shouldFallback) {
                enqueueImmediate(gen, dispatcher, future, task)
            }
            return
        }

        var cancelReturnedHandle = false
        synchronized(delayedLock) {
            if (delayedSlot === slot && !slot.promotedOrCancelled) {
                slot.handle = handle
            } else {
                cancelReturnedHandle = true
            }
        }
        if (cancelReturnedHandle) {
            handle.cancel()
        }
    }

    private fun promoteDelayedSlot(slot: DelayedSlot) {
        val handleToCancel: Flypy14ScheduledTask?
        synchronized(delayedLock) {
            if (delayedSlot !== slot || slot.promotedOrCancelled) return
            slot.promotedOrCancelled = true
            delayedSlot = null
            handleToCancel = slot.handle
            slot.handle = null
        }
        handleToCancel?.cancel()
        enqueueImmediate(slot.generation, slot.dispatcher, slot.future, slot.task)
    }

    private fun enqueueImmediate(
        gen: Long,
        dispatcher: (Runnable) -> Unit,
        future: CompletableFuture<Unit>,
        task: () -> Unit
    ) {
        if (!isCurrent(gen)) {
            future.complete(Unit)
            clearActiveIfMatches(future)
            return
        }

        var replaced: PendingJob?
        var wave: Long
        while (true) {
            val current = latestPending.get()
            if (!isCurrent(gen) || (current != null && current.generation > gen)) {
                future.complete(Unit)
                clearActiveIfMatches(future)
                return
            }
            wave = current?.waveId ?: nextWaveId.incrementAndGet()
            val job = PendingJob(gen, wave, future, task)
            if (latestPending.compareAndSet(current, job)) {
                replaced = current
                break
            }
        }

        if (replaced != null) {
            replaced.future.complete(Unit)
            return
        }

        try {
            dispatcher.invoke(
                Runnable {
                    val nextJob = latestPending.getAndSet(null) ?: return@Runnable
                    try {
                        if (isCurrent(nextJob.generation)) {
                            nextJob.task.invoke()
                        }
                    } finally {
                        nextJob.future.complete(Unit)
                    }
                }
            )
        } catch (_: Throwable) {
            while (true) {
                val current = latestPending.get()
                if (current == null || current.waveId != wave) break
                if (latestPending.compareAndSet(current, null)) {
                    current.future.complete(Unit)
                    clearActiveIfMatches(current.future)
                    break
                }
            }
            future.complete(Unit)
            clearActiveIfMatches(future)
        }
    }

    fun awaitCurrentIfPending(timeoutMs: Long) {
        if (timeoutMs <= 0L) return
        val currentGen = generation.get()
        val pendingDelayed = synchronized(delayedLock) {
            delayedSlot?.takeIf { it.generation == currentGen && !it.promotedOrCancelled }
        }
        if (pendingDelayed != null) {
            promoteDelayedSlot(pendingDelayed)
        }
        val future = synchronized(activeLock) {
            if (activeGeneration == currentGen) activeFuture else null
        } ?: return
        if (!future.isDone) {
            runCatching { future.get(timeoutMs, TimeUnit.MILLISECONDS) }
        }
    }

    private fun clearActiveIfMatches(target: CompletableFuture<Unit>) {
        synchronized(activeLock) {
            if (activeFuture === target) {
                activeGeneration = -1L
                activeFuture = null
            }
        }
    }

    private fun cancelDelayed() {
        val cancelled: DelayedSlot?
        val handleToCancel: Flypy14ScheduledTask?
        synchronized(delayedLock) {
            cancelled = delayedSlot
            delayedSlot = null
            if (cancelled != null && !cancelled.promotedOrCancelled) {
                cancelled.promotedOrCancelled = true
                handleToCancel = cancelled.handle
                cancelled.handle = null
            } else {
                handleToCancel = null
            }
        }
        handleToCancel?.cancel()
        cancelled?.future?.complete(Unit)
    }

    private fun cancelPending() {
        val dropped = latestPending.getAndSet(null)
        dropped?.future?.complete(Unit)
        synchronized(activeLock) {
            activeGeneration = -1L
            activeFuture = null
        }
    }
}

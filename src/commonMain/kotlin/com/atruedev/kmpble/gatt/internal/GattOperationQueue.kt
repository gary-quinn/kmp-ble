package com.atruedev.kmpble.gatt.internal

import com.atruedev.kmpble.connection.GattOperationTimeoutOverride
import com.atruedev.kmpble.error.BleException
import com.atruedev.kmpble.error.ConnectionFailureReason
import com.atruedev.kmpble.error.ConnectionLost
import com.atruedev.kmpble.error.OperationFailed
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Serializes GATT operations into a single-consumer queue with timeout support.
 *
 * Acceptance is controlled by channel lifecycle: [start] opens a new channel,
 * [drain] closes it. [Channel.trySend] on a closed channel fails atomically,
 * eliminating the TOCTOU window that a separate flag would introduce.
 *
 * [start] and [drain] are confined to the owning peripheral's serialized
 * dispatcher (`limitedParallelism(1)`). [close] may be invoked from any
 * teardown thread (e.g. ViewModel.onCleared() / deinit) and relies on
 * [kotlinx.atomicfu.atomic] [inFlightJobs] for thread-safe cancellation.
 * [enqueue] reads the [kotlinx.atomicfu.atomic] [state] snapshot from any
 * coroutine context.
 *
 * ## Cancellation propagation
 *
 * Each action runs as a child job of the queue scope, joined by the drain loop.
 * When the caller's coroutine is cancelled or its [withTimeout] fires, the
 * in-flight action's child job is cancelled, so the action observes
 * [kotlinx.coroutines.CancellationException] and can clean up (e.g. abort a
 * reliable-write transaction). An entry that has not started yet is claimed by
 * the caller instead ([QueueEntry.tryCancel]) and never runs, so a cancelled
 * caller returns at once even behind a busy queue. Without this, a cancelled
 * caller would leave the action running to completion in the background --
 * harmless for a plain read, fatal for a multi-chunk reliable write that could
 * commit after the caller already gave up.
 *
 * When the action did start, the cancellation only returns to the caller after
 * that cleanup ran: see [awaitActionCleanup]. A `join()` in a cancelled
 * coroutine resumes at once, so without [kotlinx.coroutines.NonCancellable] the
 * caller would observe cancellation while the transaction was still open on the
 * device.
 */
internal class GattOperationQueue(
    private val scope: CoroutineScope,
) {
    private class QueueEntry(
        val action: suspend () -> Unit,
        /** Fails the waiting caller when the entry is skipped instead of run. */
        val onSkip: (Throwable) -> Unit,
    ) {
        /**
         * Entry lifecycle, claimed by whoever gets there first:
         *
         * - [Status.Queued] -> [Status.Running] by the drain loop, which then
         *   runs [action];
         * - [Status.Queued] -> [Status.Cancelled] by the caller, which returns
         *   immediately afterwards: the drain loop never starts an entry it did
         *   not claim, so no platform transaction can begin after the caller
         *   gave up, not even behind a busy queue.
         *
         * Losing the claim tells the caller [action] is (or is about to be)
         * running, so it must wait for that action's cleanup via [job].
         */
        private val status = atomic(Status.Queued)

        /** The child job running [action]; completed once the drain loop starts it. */
        val job = CompletableDeferred<Job>()

        /** Drain loop: claim the entry for execution. */
        fun tryStart(): Boolean = status.compareAndSet(Status.Queued, Status.Running)

        /** Caller: claim the entry for cancellation; true means [action] never ran. */
        fun tryCancel(): Boolean = status.compareAndSet(Status.Queued, Status.Cancelled)

        private enum class Status {
            Queued,
            Running,
            Cancelled,
        }
    }

    private data class QueueState(
        val channel: Channel<QueueEntry>,
        val drainJob: Job?,
        val operationTimeout: Duration,
    )

    private val state =
        atomic(
            QueueState(
                channel = Channel(Channel.UNLIMITED),
                drainJob = null,
                operationTimeout = DEFAULT_OPERATION_TIMEOUT,
            ),
        )

    /**
     * Child jobs currently running an action. Thread-safe via [atomic] so
     * [start] and [close] can cancel in-flight actions from any thread while
     * [enqueue]'s action closure updates the set on the queue scope.
     */
    private val inFlightJobs = atomic(emptySet<Job>())

    fun start(timeout: Duration? = null) {
        val prev = state.value
        drainChannel(prev.channel)
        prev.drainJob?.cancel()
        cancelInFlight()

        val ch = Channel<QueueEntry>(Channel.UNLIMITED)
        val job =
            scope.launch {
                try {
                    for (entry in ch) {
                        // A caller that cancelled while queued claimed the entry;
                        // never start an action nobody is waiting for.
                        if (entry.tryStart()) entry.action()
                    }
                } finally {
                    // Backstop: a cancelled drain loop must not leave queued
                    // callers waiting for an action that will never start.
                    skipPending(ch)
                }
            }
        state.value =
            QueueState(
                channel = ch,
                drainJob = job,
                operationTimeout = timeout ?: prev.operationTimeout,
            )
    }

    /**
     * [timeout] is only the per-operation default: a
     * [com.atruedev.kmpble.connection.withGattOperationTimeout] scope in the
     * caller's context takes precedence, so callers can lengthen or shorten a
     * single operation without changing the connection's
     * [com.atruedev.kmpble.connection.OperationTimeouts].
     */
    suspend fun <T> enqueue(
        timeout: Duration = state.value.operationTimeout,
        block: suspend () -> T,
    ): T {
        val effectiveTimeout = currentCoroutineContext()[GattOperationTimeoutOverride]?.timeout ?: timeout
        val deferred = CompletableDeferred<T>()
        lateinit var entry: QueueEntry
        entry =
            QueueEntry(
                action = {
                    val child =
                        scope.launch {
                            try {
                                deferred.complete(block())
                            } catch (e: Throwable) {
                                deferred.completeExceptionally(e)
                            }
                        }
                    entry.job.complete(child)
                    inFlightJobs.update { it + child }
                    child.join()
                    inFlightJobs.update { it - child }
                },
                onSkip = { deferred.completeExceptionally(it) },
            )

        if (!state.value.channel
                .trySend(entry)
                .isSuccess
        ) {
            throw NotConnectedException()
        }

        return try {
            withTimeout(effectiveTimeout) {
                deferred.await()
            }
        } catch (e: Throwable) {
            // Claim the entry for cancellation. Winning means the action never
            // started: there is no transaction to unwind, so the caller returns
            // immediately even while the queue is still busy with a previous
            // action.
            if (entry.tryCancel()) throw e
            // The action is running: wait for its cleanup (e.g.
            // abortReliableWrite) before returning, so it cannot outlive the
            // caller or overlap the next queued operation.
            awaitActionCleanup(entry)
            throw e
        }
    }

    /**
     * Waits for a cancelled action's cleanup before the caller returns.
     *
     * `Job.join()` is itself cancellable, so awaiting the action with a plain
     * `join()` inside the cancelled caller's `catch` resumes immediately: the
     * caller would return while the action still had to run its cleanup, e.g.
     * leaving a prepared-write transaction open on the device (to be committed
     * later) after the caller already observed cancellation. [NonCancellable]
     * makes the wait real; [CLEANUP_TIMEOUT] bounds it so a platform callback
     * that never returns cannot hang the caller.
     */
    private suspend fun awaitActionCleanup(entry: QueueEntry) {
        withContext(NonCancellable) {
            withTimeoutOrNull(CLEANUP_TIMEOUT) {
                val child = entry.job.await()
                child.cancel()
                child.join()
            }
        }
    }

    /**
     * Like [enqueue], but maps internal queue failures and unexpected platform
     * throwables to [BleException] so callers can catch a single public type.
     */
    suspend fun <T> enqueueBle(
        timeout: Duration = state.value.operationTimeout,
        block: suspend () -> T,
    ): T =
        try {
            enqueue(timeout, block)
        } catch (e: BleException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotConnectedException) {
            throw BleException(
                ConnectionLost(
                    reason = "Peripheral is not connected",
                    failureReason = ConnectionFailureReason.LINK_LOSS,
                ),
            )
        } catch (e: Throwable) {
            throw BleException(
                e.asPlatformConnectionLoss()
                    ?: OperationFailed(e.message ?: "GATT operation failed"),
            )
        }

    fun drain() {
        drainChannel(state.value.channel)
    }

    fun close() {
        val s = state.value
        drainChannel(s.channel)
        s.drainJob?.cancel()
        cancelInFlight()
    }

    /**
     * Cancel any action currently running, e.g. when (re)connecting.
     *
     * A child job launched between [scope.launch] and [inFlightJobs] registration
     * can be missed by [getAndSet]. Callers that own [scope] (e.g.
     * [com.atruedev.kmpble.peripheral.internal.PeripheralContext.close]) must
     * cancel the scope after [close] as the backstop.
     */
    private fun cancelInFlight() {
        val jobs = inFlightJobs.getAndSet(emptySet())
        jobs.forEach { it.cancel() }
    }

    private fun drainChannel(ch: Channel<QueueEntry>) {
        ch.close()
        skipPending(ch)
    }

    /** Fails and unblocks every entry still queued in [ch]. */
    private fun skipPending(ch: Channel<QueueEntry>) {
        while (true) {
            val entry = ch.tryReceive().getOrNull() ?: break
            entry.onSkip(NotConnectedException())
        }
    }
}

internal class NotConnectedException : Exception("Peripheral is not connected")

private val DEFAULT_OPERATION_TIMEOUT = 10.seconds

/**
 * Upper bound on waiting for a cancelled action's cleanup ([awaitActionCleanup]).
 * Cancellation reaches the action at its next suspension point, so the normal
 * case completes in microseconds; this only guards against a platform GATT
 * callback that never returns -- a hung device must not hang the caller.
 */
private val CLEANUP_TIMEOUT = 2.seconds

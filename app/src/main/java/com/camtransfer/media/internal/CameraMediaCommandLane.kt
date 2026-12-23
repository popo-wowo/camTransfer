package com.camtransfer.media.internal

import com.camtransfer.media.CameraMediaCommandPriority
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class CameraMediaCommandLane(
    private val stateMutex: Mutex = Mutex(),
) {
    private val waiters = mutableListOf<QueuedCommand>()
    private var active = false
    private var nextSequence = 0L

    suspend fun <T> run(
        priority: CameraMediaCommandPriority,
        block: suspend () -> T,
    ): T {
        check(currentCoroutineContext()[LaneExecution.Key] == null) {
            "reentrant camera media lane entry is forbidden"
        }
        acquire(priority)
        try {
            return withContext(LaneExecution) { block() }
        } finally {
            // A cancelled owner still has to pass the lane on, even when the mutex is busy.
            withContext(NonCancellable) { releaseNext() }
        }
    }

    private suspend fun acquire(priority: CameraMediaCommandPriority) {
        val request = QueuedCommand(
            priority = priority,
            sequence = 0,
            gate = CompletableDeferred(),
        )
        val immediate = stateMutex.withLock {
            if (!active && waiters.isEmpty()) {
                active = true
                true
            } else {
                request.sequence = nextSequence++
                waiters += request
                false
            }
        }
        if (immediate) {
            try {
                currentCoroutineContext().ensureActive()
            } catch (error: CancellationException) {
                withContext(NonCancellable) { releaseNext() }
                throw error
            }
            return
        }

        try {
            request.gate.await()
        } catch (error: CancellationException) {
            // The previous owner may already have handed this waiter the grant.
            withContext(NonCancellable) {
                val ownedLane = stateMutex.withLock {
                    if (waiters.remove(request)) false else request.granted
                }
                if (ownedLane) releaseNext()
            }
            throw error
        }
    }

    private suspend fun releaseNext() {
        val next = stateMutex.withLock {
            val selected = waiters.minWithOrNull(
                compareBy<QueuedCommand> { it.priority.rank }
                    .thenBy { it.sequence },
            )
            if (selected == null) {
                active = false
            } else {
                waiters.remove(selected)
                selected.granted = true
            }
            selected
        }
        next?.gate?.complete(Unit)
    }

    private data class QueuedCommand(
        val priority: CameraMediaCommandPriority,
        var sequence: Long,
        val gate: CompletableDeferred<Unit>,
        var granted: Boolean = false,
    )
}

private object LaneExecution : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<LaneExecution>
}

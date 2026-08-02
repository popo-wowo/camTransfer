package com.camtransfer.testing

import kotlinx.coroutines.CompletableDeferred
import java.util.ArrayDeque

class FakeTransportScript {
    private sealed interface Outcome {
        data class Value(val value: Any?) : Outcome
        data class Failure(val error: Throwable) : Outcome
        data class Suspended(
            val started: CompletableDeferred<Unit> = CompletableDeferred(),
            val result: CompletableDeferred<Any?> = CompletableDeferred(),
        ) : Outcome
    }

    private data class Step(
        val operation: String,
        val outcome: Outcome,
    )

    private val lock = Any()
    private val steps = ArrayDeque<Step>()
    private val suspendedByOperation = mutableMapOf<String, ArrayDeque<Outcome.Suspended>>()
    private val mutableCalls = mutableListOf<String>()
    private var activeCalls = 0
    private var mutableMaxConcurrentCalls = 0

    val calls: List<String>
        get() = synchronized(lock) { mutableCalls.toList() }

    val maxConcurrentCalls: Int
        get() = synchronized(lock) { mutableMaxConcurrentCalls }

    fun enqueue(operation: String, value: Any?): FakeTransportScript = apply {
        synchronized(lock) {
            steps.addLast(Step(operation, Outcome.Value(value)))
        }
    }

    fun enqueueFailure(operation: String, error: Throwable): FakeTransportScript = apply {
        synchronized(lock) {
            steps.addLast(Step(operation, Outcome.Failure(error)))
        }
    }

    fun enqueueSuspending(operation: String): FakeTransportScript = apply {
        synchronized(lock) {
            val outcome = Outcome.Suspended()
            suspendedByOperation.getOrPut(operation) { ArrayDeque() }.addLast(outcome)
            steps.addLast(Step(operation, outcome))
        }
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun <T> execute(operation: String): T {
        val step = synchronized(lock) {
            val next = steps.peekFirst()
                ?: throw AssertionError("Unexpected transport call actual=$operation expected=<none>")
            if (next.operation != operation) {
                throw AssertionError(
                    "Unexpected transport call actual=$operation expected=${next.operation}"
                )
            }
            steps.removeFirst()
            mutableCalls += operation
            activeCalls += 1
            mutableMaxConcurrentCalls = maxOf(mutableMaxConcurrentCalls, activeCalls)
            next
        }

        return try {
            when (val outcome = step.outcome) {
                is Outcome.Value -> outcome.value as T
                is Outcome.Failure -> throw outcome.error
                is Outcome.Suspended -> {
                    outcome.started.complete(Unit)
                    outcome.result.await() as T
                }
            }
        } finally {
            synchronized(lock) {
                activeCalls -= 1
                val suspended = step.outcome as? Outcome.Suspended
                if (suspended != null) {
                    val operationQueue = suspendedByOperation[operation]
                    operationQueue?.remove(suspended)
                    if (operationQueue?.isEmpty() == true) {
                        suspendedByOperation.remove(operation)
                    }
                }
            }
        }
    }

    suspend fun awaitCallStarted(operation: String) {
        val outcome = synchronized(lock) {
            suspendedByOperation[operation]?.peekFirst()
                ?: throw AssertionError("No suspended transport step for $operation")
        }
        outcome.started.await()
    }

    fun resume(operation: String, value: Any?) {
        val outcome = synchronized(lock) {
            val operationQueue = suspendedByOperation[operation]
                ?: throw AssertionError("No suspended transport step for $operation")
            val started = operationQueue.firstOrNull { it.started.isCompleted }
                ?: throw AssertionError("No started suspended transport step for $operation")
            operationQueue.remove(started)
            if (operationQueue.isEmpty()) {
                suspendedByOperation.remove(operation)
            }
            started
        }
        outcome.result.complete(value)
    }

    fun assertExhausted() {
        val status = synchronized(lock) {
            Triple(
                steps.map { it.operation },
                activeCalls,
                suspendedByOperation.flatMap { (operation, queue) ->
                    List(queue.size) { operation }
                }.sorted(),
            )
        }
        val (remaining, active, suspended) = status
        if (remaining.isNotEmpty() || active != 0 || suspended.isNotEmpty()) {
            throw AssertionError(
                "Transport script not exhausted remaining=$remaining active=$active suspended=$suspended"
            )
        }
    }
}

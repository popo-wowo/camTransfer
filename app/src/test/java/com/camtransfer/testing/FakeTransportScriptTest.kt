package com.camtransfer.testing

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class FakeTransportScriptTest {
    @Test
    fun executesScriptedCallsInOrder() = runBlocking {
        val script = FakeTransportScript()
            .enqueue("catalog", listOf(1, 2))
            .enqueue("thumbnail:1", byteArrayOf(1))

        assertEquals(listOf(1, 2), script.execute<List<Int>>("catalog"))
        assertArrayEquals(byteArrayOf(1), script.execute<ByteArray>("thumbnail:1"))
        assertEquals(listOf("catalog", "thumbnail:1"), script.calls)
        script.assertExhausted()
    }

    @Test
    fun propagatesScriptedFailure() = runBlocking {
        val failure = IOException("socket closed")
        val script = FakeTransportScript().enqueueFailure("preview:7", failure)

        try {
            script.execute<ByteArray>("preview:7")
            fail("Expected scripted transport failure")
        } catch (actual: IOException) {
            assertSame(failure, actual)
        }
        script.assertExhausted()
    }

    @Test
    fun recordsMaximumPhysicalConcurrency() = runBlocking {
        val script = FakeTransportScript().enqueueSuspending("download:1")

        val first = async { script.execute<Unit>("download:1") }
        script.awaitCallStarted("download:1")

        assertEquals(1, script.maxConcurrentCalls)
        script.resume("download:1", Unit)
        first.await()
        script.assertExhausted()
    }

    @Test
    fun unexpectedCallDoesNotConsumeExpectedStep() = runBlocking {
        val script = FakeTransportScript().enqueue("catalog", 7)

        try {
            script.execute<Int>("thumbnail:7")
            fail("Expected operation-order assertion")
        } catch (error: AssertionError) {
            assertTrue(error.message.orEmpty().contains("expected=catalog"))
        }

        assertEquals(7, script.execute<Int>("catalog"))
        script.assertExhausted()
    }

    @Test
    fun cancellationCleansSuspendedCallBeforeExhaustion() = runBlocking {
        val script = FakeTransportScript().enqueueSuspending("download:9")
        val call = async { script.execute<Unit>("download:9") }
        script.awaitCallStarted("download:9")

        try {
            script.assertExhausted()
            fail("Expected active transport assertion")
        } catch (error: AssertionError) {
            assertTrue(error.message.orEmpty().contains("active=1"))
            assertTrue(error.message.orEmpty().contains("suspended=[download:9]"))
        }

        call.cancelAndJoin()
        script.assertExhausted()

        try {
            script.resume("download:9", Unit)
            fail("Cancelled transport call must not remain resumable")
        } catch (error: AssertionError) {
            assertTrue(error.message.orEmpty().contains("No suspended transport step"))
        }
    }

    @Test
    fun repeatedSuspendingOperationsKeepIndependentStepState() = runBlocking {
        val script = FakeTransportScript()
            .enqueueSuspending("chunk")
            .enqueueSuspending("chunk")

        val first = async { script.execute<Int>("chunk") }
        script.awaitCallStarted("chunk")
        script.resume("chunk", 1)
        assertEquals(1, first.await())

        val second = async { script.execute<Int>("chunk") }
        script.awaitCallStarted("chunk")
        script.resume("chunk", 2)
        assertEquals(2, second.await())

        script.assertExhausted()
    }
}

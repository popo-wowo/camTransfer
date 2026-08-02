package com.camtransfer.testing

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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
}

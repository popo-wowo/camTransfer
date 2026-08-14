package com.camtransfer.runtime

import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraCatalogSnapshot
import com.camtransfer.media.CameraCommandContext
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.media.PhysicalCleanupOutcome
import com.camtransfer.media.ActiveSessionInstallProbe
import com.camtransfer.runtime.connection.PreparedCameraSession
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionMutationCoordinatorTest {

    @Test
    fun observerReceivesRealMutationIdentityAndRejectsStaleCallbacks() = runBlocking {
        lateinit var firstContext: CameraSessionOpenContext
        val observed = mutableListOf<Pair<CameraSessionIdentity, Int>>()
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory { context ->
                firstContext = context
                CameraConnectionOrchestratorContract {
                    context.publishConnectionExecution(
                        executionSnapshot(context.identity, revision = 1),
                    )
                    prepared(context.identity)
                }
            },
        )

        val first = coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP) { identity, execution ->
            observed += identity to execution.planRevision
        }
        coordinator.disconnect("replace")

        firstContext.publishConnectionExecution(executionSnapshot(first.identity, revision = 2))

        assertEquals(listOf(first.identity to 1), observed)
    }

    @Test
    fun onlyOneOrchestratorRunsInsideMutationFenceAndPreparedInstallIsAtomic() = runBlocking {
        val firstStarted = CompletableDeferred<CameraSessionOpenContext>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondCreated = CompletableDeferred<Unit>()
        var creates = 0
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory { context ->
                creates += 1
                if (creates == 2) secondCreated.complete(Unit)
                CameraConnectionOrchestratorContract {
                    if (creates == 1) {
                        firstStarted.complete(context)
                        releaseFirst.await()
                    }
                    prepared(context.identity)
                }
            },
        )

        val first = async { coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP) }
        firstStarted.await()
        assertNull(coordinator.currentSession())

        val second = async { coordinator.connect("camera-b", CameraTransportKind.WIFI_PTP) }
        assertFalse(secondCreated.isCompleted)

        releaseFirst.complete(Unit)
        val firstSession = first.await()
        val secondSession = second.await()

        assertEquals("camera-a", firstSession.identity.cameraID)
        assertEquals("camera-b", secondSession.identity.cameraID)
        assertSame(secondSession, coordinator.currentSession())
        assertTrue(secondCreated.isCompleted)
    }

    @Test
    fun preparedIdentityMustMatchExpectedSessionGenerationAndTransportBeforeInstall() = runBlocking {
        val mismatches = listOf<(CameraSessionIdentity) -> CameraSessionIdentity>(
            { it.copy(cameraID = "camera-wrong") },
            { it.copy(sessionID = UUID.randomUUID()) },
            { it.copy(generation = it.generation + 1) },
            { it.copy(transport = CameraTransportKind.USB_MTP) },
        )

        mismatches.forEach { mismatch ->
            var cleanupCount = 0
            val coordinator = SessionMutationCoordinator(
                sessionFactory = CameraSessionFactory { context ->
                    CameraConnectionOrchestratorContract {
                        prepared(mismatch(context.identity)) { cleanupCount += 1 }
                    }
                },
            )

            val failure = runCatching {
                coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP)
            }.exceptionOrNull()

            assertTrue(failure is IllegalStateException)
            assertNull(coordinator.currentSession())
            assertEquals(1, cleanupCount)
        }
    }

    @Test
    fun disconnectFencesThenCancelsChildrenClosesOperationsAndRunsPhysicalCleanupOnce() = runBlocking {
        val events = mutableListOf<String>()
        lateinit var openContext: CameraSessionOpenContext
        val operations = RecordingTransportOperations(onClose = { events += "operations-close" })
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory { context ->
                openContext = context
                CameraConnectionOrchestratorContract {
                    prepared(
                        identity = context.identity,
                        operations = operations,
                        cleanup = { events += "physical-cleanup" },
                    )
                }
            },
            children = object : ActiveSessionChildren {
                override suspend fun cancelAndJoin(identity: CameraSessionIdentity) {
                    assertFalse(openContext.acceptsCallback(identity.cameraID))
                    events += "children-cancel-join"
                }
            },
        )

        coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP)
        val first = coordinator.disconnect("user-exit")
        val second = coordinator.disconnect("duplicate-exit")

        assertEquals(PhysicalCleanupOutcome.CLOSED, first)
        assertEquals(PhysicalCleanupOutcome.CLOSED, second)
        assertEquals(
            listOf("children-cancel-join", "operations-close", "physical-cleanup"),
            events,
        )
        assertEquals(1, operations.closeCount)
        assertNull(coordinator.currentSession())
    }

    @Test
    fun transportLossFencesPublishesClosesPhysicalTransportThenJoinsChildren() = runBlocking {
        val events = mutableListOf<String>()
        lateinit var openContext: CameraSessionOpenContext
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory { context ->
                openContext = context
                CameraConnectionOrchestratorContract {
                    prepared(
                        identity = context.identity,
                        operations = RecordingTransportOperations(),
                        cleanup = { events += "transport-terminated" },
                    )
                }
            },
            children = ActiveSessionChildren { events += "children-joined" },
        )
        val session = coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP)

        coordinator.terminateTransportLoss(session.identity, "fatal-ptp") {
            assertFalse(openContext.acceptsCallback(session.identity.cameraID))
            events += "fence-invalidated"
            events += "failure-published"
        }

        assertEquals(
            listOf("fence-invalidated", "failure-published", "transport-terminated", "children-joined"),
            events,
        )
        assertNull(coordinator.currentSession())
    }

    @Test
    fun orchestratorFailureCannotLeaveAnActiveSessionInstalled() = runBlocking {
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory {
                CameraConnectionOrchestratorContract { error("connect failed") }
            },
        )

        val failure = runCatching {
            coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP)
        }.exceptionOrNull()

        assertEquals("connect failed", failure?.message)
        assertNull(coordinator.currentSession())
    }

    @Test
    fun operationsCloseFailureStillRunsPhysicalCleanupAndRemovesActiveSession() = runBlocking {
        var physicalCleanupCount = 0
        val operations = RecordingTransportOperations(
            closeFailure = IllegalStateException("operations close failed"),
        )
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory { context ->
                CameraConnectionOrchestratorContract {
                    prepared(
                        identity = context.identity,
                        operations = operations,
                        cleanup = { physicalCleanupCount += 1 },
                    )
                }
            },
        )
        coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP)

        val failure = runCatching { coordinator.disconnect("transport-loss") }.exceptionOrNull()

        assertEquals("operations close failed", failure?.message)
        assertNull(coordinator.currentSession())
        assertEquals(1, operations.closeCount)
        assertEquals(1, physicalCleanupCount)
    }

    @Test
    fun childCancellationFailureStillClosesSessionAndPreservesFirstFailure() = runBlocking {
        var physicalCleanupCount = 0
        val operations = RecordingTransportOperations(
            closeFailure = IllegalStateException("operations close failed"),
        )
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory { context ->
                CameraConnectionOrchestratorContract {
                    prepared(
                        identity = context.identity,
                        operations = operations,
                        cleanup = { physicalCleanupCount += 1 },
                    )
                }
            },
            children = ActiveSessionChildren { error("children cancel failed") },
        )
        coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP)

        val failure = runCatching { coordinator.disconnect("transport-loss") }.exceptionOrNull()

        assertEquals("children cancel failed", failure?.message)
        assertEquals(listOf("operations close failed"), failure?.suppressed?.map { it.message })
        assertNull(coordinator.currentSession())
        assertEquals(1, operations.closeCount)
        assertEquals(1, physicalCleanupCount)
    }

    @Test
    fun preparedCleanupFailureDoesNotReplaceIdentityMismatch() = runBlocking {
        lateinit var context: CameraSessionOpenContext
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory { created ->
                context = created
                CameraConnectionOrchestratorContract {
                    prepared(
                        identity = created.identity.copy(sessionID = UUID.randomUUID()),
                        cleanup = { error("prepared cleanup failed") },
                    )
                }
            },
        )

        val failure = runCatching {
            coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP)
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains("identity does not match"))
        assertEquals(listOf("prepared cleanup failed"), failure?.suppressed?.map { it.message })
        assertFalse(context.acceptsCallback("camera-a"))
        assertNull(coordinator.currentSession())
    }

    @Test
    fun failureAfterOwnershipTransferRollsBackExactlyOnceAndFencesGeneration() = runBlocking {
        var physicalCleanupCount = 0
        lateinit var context: CameraSessionOpenContext
        val coordinator = SessionMutationCoordinator.forTesting(
            sessionFactory = CameraSessionFactory { created ->
                context = created
                CameraConnectionOrchestratorContract {
                    prepared(created.identity) { physicalCleanupCount += 1 }
                }
            },
            activeSessionInstallProbe = ActiveSessionInstallProbe {
                error("post-transfer installation failed")
            },
        )

        val failure = runCatching {
            coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP)
        }.exceptionOrNull()

        assertEquals("post-transfer installation failed", failure?.message)
        assertEquals(1, physicalCleanupCount)
        assertFalse(context.acceptsCallback("camera-a"))
        assertNull(coordinator.currentSession())
    }

    @Test
    fun repeatedAndConcurrentCloseAfterOperationsFailureRunsTerminalCleanupOnlyOnce() = runBlocking {
        var physicalCleanupCount = 0
        val operations = RecordingTransportOperations(
            closeFailure = IllegalStateException("operations close failed"),
        )
        val coordinator = SessionMutationCoordinator(
            sessionFactory = CameraSessionFactory { context ->
                CameraConnectionOrchestratorContract {
                    prepared(context.identity, operations) { physicalCleanupCount += 1 }
                }
            },
        )
        val session = coordinator.connect("camera-a", CameraTransportKind.WIFI_PTP)

        val failures = listOf(
            async { runCatching { session.close("first") }.exceptionOrNull() },
            async { runCatching { session.close("second") }.exceptionOrNull() },
        ).awaitAll()
        val repeated = runCatching { session.close("third") }.exceptionOrNull()

        assertEquals(listOf("operations close failed", "operations close failed"), failures.map { it?.message })
        assertEquals("operations close failed", repeated?.message)
        assertSame(failures[0], failures[1])
        assertSame(failures[0], repeated)
        assertEquals(1, operations.closeCount)
        assertEquals(1, physicalCleanupCount)
    }

    private fun prepared(
        identity: CameraSessionIdentity,
        operations: CameraTransportOperations = RecordingTransportOperations(),
        cleanup: suspend (String) -> Unit = {},
    ): PreparedCameraSession = PreparedCameraSession(
        identity = identity,
        capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
        operations = operations,
        cleanup = cleanup,
    )

    private fun executionSnapshot(
        identity: CameraSessionIdentity,
        revision: Int,
    ) = com.camtransfer.runtime.connection.CameraConnectionExecutionSnapshot(
        connectionSessionID = identity.sessionID,
        generation = identity.generation,
        planID = "plan",
        planRevision = revision,
        revisionHistory = emptyList(),
        matchedRuleID = "rule",
        completedBarriers = emptySet(),
        evidence = emptyMap(),
        currentBarrier = com.camtransfer.runtime.connection.CameraConnectionBarrier.DISCOVERING,
        firstFailure = null,
    )

    private class RecordingTransportOperations(
        private val onClose: suspend () -> Unit = {},
        private val closeFailure: Throwable? = null,
    ) : CameraTransportOperations {
        var closeCount = 0

        override suspend fun queryCatalog(
            context: CameraCommandContext,
            query: CameraCatalogQuery,
        ): CameraCatalogSnapshot = error("not used")

        override suspend fun readObjectInfo(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): CameraObjectDetails = error("not used")

        override suspend fun readThumbnail(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): ByteArray = error("not used")

        override suspend fun readPreview(
            context: CameraCommandContext,
            media: CameraMediaReference,
        ): ByteArray = error("not used")

        override suspend fun writeOriginal(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long = error("not used")

        override suspend fun writeCompressed(
            context: CameraCommandContext,
            media: CameraMediaReference,
            sink: CameraDownloadSink,
        ): Long = error("not used")

        override suspend fun drainCancelledCommand(
            context: CameraCommandContext,
        ): PhysicalCleanupOutcome = PhysicalCleanupOutcome.DRAINED

        override suspend fun close(reason: String): PhysicalCleanupOutcome {
            closeCount += 1
            onClose()
            closeFailure?.let { throw it }
            return PhysicalCleanupOutcome.CLOSED
        }
    }
}

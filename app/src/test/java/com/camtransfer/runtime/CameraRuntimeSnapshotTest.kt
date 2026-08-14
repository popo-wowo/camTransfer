package com.camtransfer.runtime

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.camtransfer.runtime.connection.CameraConnectionBarrier
import com.camtransfer.runtime.connection.CameraConnectionEvidence
import com.camtransfer.runtime.connection.CameraConnectionExecutionSnapshot
import com.camtransfer.runtime.connection.CameraConnectionFailure
import com.camtransfer.runtime.connection.CameraConnectionFailureKind
import com.camtransfer.service.CameraConnectionIssue

class CameraRuntimeSnapshotTest {

    @Test
    fun firstTypedPairingFailureIsNotOverwrittenByLaterCleanupFailure() {
        val first = CameraConnectionIssue.pairingAckPending()
        val initialFailure = CameraRuntimeReducer.reduce(
            CameraRuntimeSnapshot.initial(),
            CameraRuntimeEvent.Failed(null, UUID.randomUUID(), first),
        )

        val afterCleanupFailure = CameraRuntimeReducer.reduce(
            initialFailure,
            CameraRuntimeEvent.Failed(null, UUID.randomUUID(), CameraConnectionIssue.unknown(
                com.camtransfer.service.CameraConnectionStep.PairingConfirmation,
                "cleanup failed",
            )),
        )

        assertEquals(first, afterCleanupFailure.startupIssue)
        assertEquals(initialFailure, afterCleanupFailure)
    }

    @Test
    fun oldSessionReadyAndTerminalEventsCannotOverwriteCurrentGeneration() {
        val old = sessionIdentity(generation = 6)
        val current = sessionIdentity(generation = 7)
        val currentSnapshot = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.TransportReady(current),
        )

        assertEquals(
            currentSnapshot,
            CameraRuntimeReducer.reduce(currentSnapshot, CameraRuntimeEvent.SessionReady(old)),
        )
        assertEquals(
            currentSnapshot,
            CameraRuntimeReducer.reduce(currentSnapshot, CameraRuntimeEvent.Disconnecting(old)),
        )
        assertEquals(
            currentSnapshot,
            CameraRuntimeReducer.reduce(currentSnapshot, CameraRuntimeEvent.Disconnected(old)),
        )
        assertEquals(
            currentSnapshot,
            CameraRuntimeReducer.reduce(
                currentSnapshot,
                CameraRuntimeEvent.Failed(old, UUID.randomUUID()),
            ),
        )
    }

    @Test
    fun oldSessionReadyCannotReplaceNewConnectingGeneration() {
        val old = sessionIdentity(generation = 8)
        val newGeneration = 9L
        val current = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.Connecting(newGeneration),
            connection = CameraConnectionExecutionSnapshot(
                connectionSessionID = UUID.randomUUID(),
                generation = newGeneration,
                planID = "plan-new",
                planRevision = 1,
                revisionHistory = emptyList(),
                matchedRuleID = "rule-new",
                completedBarriers = emptySet(),
                evidence = emptyMap(),
                currentBarrier = CameraConnectionBarrier.DISCOVERING,
                firstFailure = null,
            ),
        )

        assertEquals(current, CameraRuntimeReducer.reduce(current, CameraRuntimeEvent.SessionReady(old)))
    }

    @Test
    fun idleSnapshotRejectsExecutionFromClosedSession() {
        val closed = sessionIdentity(generation = 10)
        val current = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.Idle,
            connection = null,
        )
        val execution = CameraConnectionExecutionSnapshot(
            connectionSessionID = closed.sessionID,
            generation = closed.generation,
            planID = "closed-plan",
            planRevision = 1,
            revisionHistory = emptyList(),
            matchedRuleID = "closed-rule",
            completedBarriers = emptySet(),
            evidence = emptyMap(),
            currentBarrier = CameraConnectionBarrier.DISCOVERING,
            firstFailure = null,
        )

        assertEquals(
            current,
            CameraRuntimeReducer.reduce(
                current,
                CameraRuntimeEvent.ConnectionExecutionChanged(execution, admitted = false),
            ),
        )
    }

    @Test
    fun connectionExecutionIsObservableWithoutGalleryReady() {
        val session = sessionIdentity(generation = 9)
        val failure = CameraConnectionFailure(
            kind = CameraConnectionFailureKind.PTP_INIT_REJECTED,
            barrier = CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
            detail = "init rejected",
        )
        val execution = CameraConnectionExecutionSnapshot(
            connectionSessionID = session.sessionID,
            generation = session.generation,
            planID = "plan-current",
            planRevision = 2,
            revisionHistory = emptyList(),
            matchedRuleID = "rule-current",
            completedBarriers = setOf(CameraConnectionBarrier.DISCOVERING),
            evidence = emptyMap(),
            currentBarrier = CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
            firstFailure = failure,
        )

        val snapshot = CameraRuntimeSnapshot.initial().copy(connection = execution)

        assertFalse(snapshot.galleryReady)
        assertEquals(2, snapshot.connection?.planRevision)
        assertEquals(failure, snapshot.connection?.firstFailure)
    }

    @Test
    fun connectionExecutionDefensivelyCopiesCallerCollections() {
        val completed = mutableSetOf(
            CameraConnectionBarrier.DISCOVERING,
            CameraConnectionBarrier.IDENTITY_RESOLVED,
        )
        val evidence = mutableMapOf<CameraConnectionBarrier, CameraConnectionEvidence>(
            CameraConnectionBarrier.DISCOVERING to CameraConnectionEvidence.DiscoveryCompleted(
                planRevision = 1,
                ruleId = "rule",
                endpointCount = 1,
            ),
            CameraConnectionBarrier.IDENTITY_RESOLVED to CameraConnectionEvidence.IdentityResolved(
                planRevision = 1,
                ruleId = "rule",
                cameraID = "camera-a",
                bleEndpoint = com.camtransfer.runtime.connection.CameraBleEndpointEvidence("endpoint"),
                compatibilityFamily = com.camtransfer.runtime.connection.CameraCompatibilityFamilyEvidence.ExplicitUnknown("test"),
            ),
        )
        val revisions = mutableListOf<com.camtransfer.runtime.connection.CameraPlanRevisionRecord>()
        val execution = CameraConnectionExecutionSnapshot(
            connectionSessionID = UUID.randomUUID(),
            generation = 1,
            planID = "immutable-plan",
            planRevision = 1,
            revisionHistory = revisions,
            matchedRuleID = "rule",
            completedBarriers = completed,
            evidence = evidence,
            currentBarrier = CameraConnectionBarrier.IDENTITY_RESOLVED,
            firstFailure = null,
        )

        completed += CameraConnectionBarrier.PAIRED_OR_RECONNECTED
        evidence.clear()
        revisions.clear()

        assertEquals(
            setOf(CameraConnectionBarrier.DISCOVERING, CameraConnectionBarrier.IDENTITY_RESOLVED),
            execution.completedBarriers,
        )
        assertTrue(execution.evidence.containsKey(CameraConnectionBarrier.DISCOVERING))
        assertTrue(execution.revisionHistory.isEmpty())
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (execution.completedBarriers as MutableSet<CameraConnectionBarrier>) += CameraConnectionBarrier.PAIRED_OR_RECONNECTED
        }
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (execution.evidence as MutableMap<CameraConnectionBarrier, CameraConnectionEvidence>).clear()
        }
    }

    @Test
    fun initialSnapshotIsNotGalleryReady() {
        assertFalse(CameraRuntimeSnapshot.initial().galleryReady)
    }

    @Test
    fun transportWithoutPublishedCatalogIsNotGalleryReady() {
        val session = sessionIdentity(generation = 1)

        val snapshot = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.TransportReady(session),
            catalog = CameraCatalogState.Absent,
        )

        assertFalse(snapshot.galleryReady)
    }

    @Test
    fun matchingPublishedCatalogIsGalleryReadyWhenDownloadDoesNotOwnLane() {
        val session = sessionIdentity(generation = 2)
        val catalog = catalogIdentity(session)

        val snapshot = CameraRuntimeSnapshot.initial().copy(
            execution = CameraExecutionState.GalleryReady(session, catalog),
            session = CameraSessionState.TransportReady(session),
            catalog = CameraCatalogState.PublishedGallerySnapshot(catalog),
            download = CameraDownloadState.Idle,
        )

        assertTrue(snapshot.galleryReady)
    }

    @Test
    fun stalePublishedCatalogCannotMakeNewSessionGalleryReady() {
        val oldSession = sessionIdentity(generation = 3)
        val newSession = sessionIdentity(generation = 4)

        val snapshot = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.TransportReady(newSession),
            catalog = CameraCatalogState.PublishedGallerySnapshot(catalogIdentity(oldSession)),
            download = CameraDownloadState.Idle,
        )

        assertFalse(snapshot.galleryReady)
    }

    @Test
    fun activeDownloadMakesGalleryNotReadyUntilExclusiveLaneIsReleased() {
        val session = sessionIdentity(generation = 5)
        val catalog = CameraCatalogState.PublishedGallerySnapshot(catalogIdentity(session))

        assertFalse(
            CameraRuntimeSnapshot.initial().copy(
                session = CameraSessionState.TransportReady(session),
                catalog = catalog,
                download = CameraDownloadState.Queued(batchID = UUID.randomUUID()),
            ).galleryReady,
        )
        assertFalse(
            CameraRuntimeSnapshot.initial().copy(
                session = CameraSessionState.TransportReady(session),
                catalog = catalog,
                download = CameraDownloadState.Active(batchID = UUID.randomUUID()),
            ).galleryReady,
        )
        assertFalse(
            CameraRuntimeSnapshot.initial().copy(
                session = CameraSessionState.TransportReady(session),
                catalog = catalog,
                download = CameraDownloadState.Stopping(batchID = UUID.randomUUID()),
            ).galleryReady,
        )
        assertFalse(
            CameraRuntimeSnapshot.initial().copy(
                session = CameraSessionState.TransportReady(session),
                catalog = catalog,
                download = CameraDownloadState.Recovering(batchID = UUID.randomUUID()),
            ).galleryReady,
        )
    }

    @Test
    fun galleryReadyTransitionsThroughDownloadAdmissionBeforeDownloading() {
        val session = sessionIdentity(generation = 6)
        val catalog = catalogIdentity(session)
        val batchID = UUID.randomUUID()
        val ready = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.TransportReady(session),
            catalog = CameraCatalogState.PublishedGallerySnapshot(catalog),
            execution = CameraExecutionState.GalleryReady(session, catalog),
        )

        val admitting = CameraRuntimeReducer.reduce(
            ready,
            CameraRuntimeEvent.DownloadAdmissionStarted(batchID),
        )
        val downloading = CameraRuntimeReducer.reduce(
            admitting,
            CameraRuntimeEvent.DownloadChanged(CameraDownloadState.Active(batchID)),
        )

        assertEquals(CameraExecutionState.DownloadAdmitting(batchID), admitting.execution)
        assertFalse(admitting.galleryReady)
        assertEquals(CameraExecutionState.Downloading(batchID), downloading.execution)
    }

    private fun sessionIdentity(generation: Long): CameraSessionIdentity = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = "camera-x-t5",
        transport = CameraTransportKind.WIFI_PTP,
        generation = generation,
    )

    private fun catalogIdentity(session: CameraSessionIdentity): CameraCatalogIdentity =
        CameraCatalogIdentity(
            cameraID = session.cameraID,
            sessionID = session.sessionID,
            catalogGeneration = 1,
            snapshotID = UUID.randomUUID(),
            queryFingerprint = "all-media",
        )
}

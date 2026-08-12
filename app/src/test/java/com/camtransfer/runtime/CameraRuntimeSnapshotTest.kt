package com.camtransfer.runtime

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.camtransfer.runtime.connection.CameraConnectionBarrier
import com.camtransfer.runtime.connection.CameraConnectionExecutionSnapshot
import com.camtransfer.runtime.connection.CameraConnectionFailure
import com.camtransfer.runtime.connection.CameraConnectionFailureKind

class CameraRuntimeSnapshotTest {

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

        val snapshot = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.TransportReady(session),
            catalog = CameraCatalogState.PublishedGallerySnapshot(catalogIdentity(session)),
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

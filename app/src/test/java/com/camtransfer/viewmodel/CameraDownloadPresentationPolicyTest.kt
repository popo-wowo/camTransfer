package com.camtransfer.viewmodel

import com.camtransfer.download.CameraDownloadItemProgress
import com.camtransfer.download.CameraDownloadProgress
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.model.CameraFile
import com.camtransfer.model.ObjectInfo
import com.camtransfer.model.TransferItem
import com.camtransfer.model.TransferState
import com.camtransfer.persistence.DownloadItemJournalRecord
import com.camtransfer.persistence.DownloadItemJournalState
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraDownloadPresentationPolicyTest {
    private val session = CameraSessionIdentity(UUID.randomUUID(), "camera-a", CameraTransportKind.WIFI_PTP, 2)
    private val batchID = UUID.randomUUID()

    @Test fun sameSessionMatchesHandlesAndReportsTransferredFraction() {
        val items = listOf(item(1), item(2))
        val projected = CameraDownloadPresentationPolicy.project(items, progress(record(2, DownloadItemJournalState.TRANSFERRING)), session)
        assertEquals(items[0], projected[0])
        assertEquals(TransferState.DOWNLOADING, projected[1].state)
        assertEquals(0.4f, projected[1].progress)
    }

    @Test fun sameHandleFromWrongGenerationOrDifferentSessionCannotChangeUi() {
        val items = listOf(item(1))
        val progress = progress(record(1, DownloadItemJournalState.COMPLETED, "content://saved/1"))
        assertEquals(items, CameraDownloadPresentationPolicy.project(items, progress, session.copy(generation = 3)))
        assertEquals(items, CameraDownloadPresentationPolicy.project(items, progress, session.copy(sessionID = UUID.randomUUID())))
        assertEquals(items, CameraDownloadPresentationPolicy.project(items, progress, null))
        assertEquals(items, CameraDownloadPresentationPolicy.project(items, progress.copy(session = null), session))
        val staleMedia = progress.items.single().let {
            val media = requireNotNull(it.media)
            it.copy(media = media.copy(locator = media.locator.copy(sessionID = UUID.randomUUID())))
        }
        assertEquals(items, CameraDownloadPresentationPolicy.project(items, progress(staleMedia), session))
    }

    @Test fun eachJournalItemKeepsItsOwnStateWhenAnotherItemFails() {
        val states = listOf(
            DownloadItemJournalState.QUEUED to TransferState.PENDING,
            DownloadItemJournalState.RESOLVING to TransferState.PENDING,
            DownloadItemJournalState.TRANSFERRING to TransferState.DOWNLOADING,
            DownloadItemJournalState.COMMITTING to TransferState.SAVING,
            DownloadItemJournalState.COMPLETED to TransferState.DONE,
            DownloadItemJournalState.PAUSED to TransferState.PENDING,
            DownloadItemJournalState.CANCELLED to TransferState.PENDING,
            DownloadItemJournalState.FAILED_RECOVERABLE to TransferState.ERROR,
            DownloadItemJournalState.FAILED_TERMINAL to TransferState.ERROR,
        )
        val projected = CameraDownloadPresentationPolicy.project(
            states.indices.map { item(it + 1) },
            progress(*states.mapIndexed { index, (state, _) -> record(index + 1, state, if (state == DownloadItemJournalState.COMPLETED) "content://saved/1" else null) }.toTypedArray()),
            session,
        )
        assertEquals(states.map { it.second }, projected.map { it.state })
        assertEquals(1f, projected[4].progress)
    }

    @Test fun completedWithoutVerifiedUriIsNeverShownAsSaved() {
        val projected = CameraDownloadPresentationPolicy.project(
            listOf(item(1)), progress(record(1, DownloadItemJournalState.COMPLETED)), session,
        ).single()
        assertEquals(TransferState.SAVING, projected.state)
    }

    @Test fun oldQueueRowCannotBeUpdatedByNewSessionWithTheSameHandle() {
        val items = listOf(item(1).copy(sourceSession = session.copy(sessionID = UUID.randomUUID())))
        val progress = progress(record(1, DownloadItemJournalState.COMPLETED, "content://saved/1"))
        assertEquals(items, CameraDownloadPresentationPolicy.project(items, progress, session))
        val unknown = listOf(item(1).copy(sourceSession = null))
        assertEquals(unknown, CameraDownloadPresentationPolicy.project(unknown, progress, session))
    }

    private fun progress(vararg entries: CameraDownloadItemProgress) = CameraDownloadProgress(batchID, session.cameraID, session, entries.toList())

    private fun record(handle: Int, state: DownloadItemJournalState, uri: String? = null) = CameraDownloadItemProgress(
        record = DownloadItemJournalRecord(
            UUID.randomUUID(), batchID, handle, "session:$handle", null, CameraMediaIdentityStrength.SESSION_ONLY.name,
            state = state, stateVersion = 1, bytesTransferred = 40, expectedBytes = 100, updatedAtEpochMillis = 1,
        ),
        media = CameraMediaReference(
            CameraMediaIdentity(session.cameraID, null, null, null, 0x3801, 100, "", "$handle.JPG", CameraMediaIdentityStrength.SESSION_ONLY),
            CameraMediaLocator(session.sessionID, 1, handle.toLong()),
        ),
        finalUri = uri,
    )

    private fun item(handle: Int) = TransferItem(CameraFile(ObjectInfo(
        handle, 1, 0x3801, 100, 0, 0, 0, 0, 0, 0, 0, "$handle.JPG", "",
    )), sourceSession = session)
}

package com.camtransfer.runtime.service

import com.camtransfer.runtime.CameraCatalogState
import com.camtransfer.runtime.CameraDownloadState
import com.camtransfer.runtime.CameraRuntimeSnapshot
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraSessionState
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.ForegroundExecutionState
import com.camtransfer.runtime.CameraPairingState
import com.camtransfer.runtime.CameraRuntimeCommand
import com.camtransfer.runtime.CameraRuntimeCommandEnvelope
import com.camtransfer.runtime.CameraRuntimeCommandResult
import com.camtransfer.runtime.CameraExecutionState
import com.camtransfer.runtime.CameraRecoveryKind
import com.camtransfer.runtime.CameraRecoveryState
import com.camtransfer.runtime.CameraSessionRuntime
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CameraRuntimeServicePolicyTest {
    @Test
    fun backgroundCannotStartANewServiceButAnExistingOneCanFinishItsGallery() {
        fun issue(cameraPermission: Boolean, foreground: Boolean, running: Boolean) =
            CameraRuntimeServiceStartPolicy.accessIssue(
                CameraRuntimeCommand.LoadGallery("all"), foreground, running, cameraPermission,
            )
        assertEquals(CameraRuntimeAccessIssue.CAMERA_PERMISSION, issue(false, true, true))
        assertEquals(CameraRuntimeAccessIssue.FOREGROUND_DENIED, issue(true, false, false))
        assertEquals(null, issue(true, false, true))
        assertEquals(null, issue(true, true, false))
        listOf(
            CameraRuntimeCommand.Disconnect("cleanup"),
            CameraRuntimeCommand.PauseDownload(UUID.randomUUID()),
            CameraRuntimeCommand.DiscardRecovery(UUID.randomUUID()),
        ).forEach { command ->
            assertEquals(null, CameraRuntimeServiceStartPolicy.accessIssue(command, false, false, false))
        }
    }

    @Test
    fun connectionPreflightUsesClickedCameraRecordInsteadOfChangedSelection() {
        val service = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt").readText()
        val cameraService = File("src/main/java/com/camtransfer/service/CameraService.kt").readText()

        assertTrue(service.contains("registrationConsistencyIssue(cameraID)"))
        assertFalse(service.contains("selected?.cameraId != cameraID"))
        assertTrue(cameraService.contains("pairingStore.load(cameraID)"))
    }

    @Test
    fun defaultGalleryFlowsAreStableAcrossRepeatedAccess() {
        val runtime = RecordingRuntime()

        assertSame(runtime.galleryPresentation, runtime.galleryPresentation)
        assertSame(runtime.galleryIntents, runtime.galleryIntents)
    }

    @Test
    fun idleBoundServiceNeedsNoForegroundOrLocks() {
        val decision = CameraRuntimeServicePolicy.decide(CameraRuntimeSnapshot.initial(), hasBoundClients = true)

        assertFalse(decision.foregroundRequired)
        assertFalse(decision.holdWifiLock)
        assertFalse(decision.stopSelf)
    }

    @Test
    fun connectingRequiresForegroundButNotWifiLock() {
        val snapshot = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.Connecting(1),
            foregroundExecution = ForegroundExecutionState.CONNECTING,
        )

        val decision = CameraRuntimeServicePolicy.decide(snapshot, hasBoundClients = false)

        assertTrue(decision.foregroundRequired)
        assertFalse(decision.holdWifiLock)
        assertFalse(decision.stopSelf)
    }

    @Test
    fun transportReadyHoldsLocksAndIdleUnboundStopsSelf() {
        val identity = CameraSessionIdentity(
            UUID.randomUUID(),
            "camera-a",
            CameraTransportKind.WIFI_PTP,
            1,
        )
        val connected = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.TransportReady(identity),
            catalog = CameraCatalogState.Absent,
            download = CameraDownloadState.Idle,
            foregroundExecution = ForegroundExecutionState.CONNECTED_DEVICE,
        )

        val connectedDecision = CameraRuntimeServicePolicy.decide(connected, hasBoundClients = false)
        assertTrue(connectedDecision.foregroundRequired)
        assertTrue(connectedDecision.holdWifiLock)
        assertTrue(connectedDecision.holdWakeLock)
        assertEquals(false, connectedDecision.stopSelf)

        assertTrue(
            CameraRuntimeServicePolicy.decide(
                CameraRuntimeSnapshot.initial(),
                hasBoundClients = false,
            ).stopSelf,
        )
    }

    @Test
    fun nullIntentCanOnlySurfaceRecoveryOfferAndNeverReconnect() {
        assertEquals(
            CameraRuntimeNullIntentAction.PUBLISH_RECOVERY_OFFER_ONLY,
            CameraRuntimeServicePolicy.nullIntentAction(),
        )
    }

    @Test
    fun pairingCommandsStartTheServiceBeforeBinding() {
        assertTrue(CameraRuntimeServiceStartPolicy.requiresStartedService(CameraRuntimeCommand.PairAndConnect))
        assertTrue(CameraRuntimeServiceStartPolicy.requiresStartedService(CameraRuntimeCommand.ConfirmPairingAndConnect))
        assertTrue(CameraRuntimeServiceStartPolicy.requiresStartedService(CameraRuntimeCommand.Connect("camera-a")))
        assertTrue(CameraRuntimeServiceStartPolicy.requiresStartedService(CameraRuntimeCommand.LoadGallery("all")))
    }

    @Test
    fun allCommandsThatMayCreateOrUseACameraSessionStartTheCameraForegroundService() {
        assertTrue(CameraRuntimeServiceStartPolicy.requiresCameraForegroundService(CameraRuntimeCommand.PairAndConnect))
        assertTrue(CameraRuntimeServiceStartPolicy.requiresCameraForegroundService(CameraRuntimeCommand.ConfirmPairingAndConnect))
        assertTrue(CameraRuntimeServiceStartPolicy.requiresCameraForegroundService(CameraRuntimeCommand.Connect("camera-a")))
        assertTrue(CameraRuntimeServiceStartPolicy.requiresCameraForegroundService(CameraRuntimeCommand.LoadGallery("all")))
        assertTrue(CameraRuntimeServiceStartPolicy.requiresCameraForegroundService(
            CameraRuntimeCommand.StartManualDownload(UUID.randomUUID(), listOf("media"), com.camtransfer.download.DownloadTransferMode.ORIGINAL),
        ))
        assertTrue(CameraRuntimeServiceStartPolicy.requiresCameraForegroundService(
            CameraRuntimeCommand.StartQuickDownload(
                UUID.randomUUID(),
                "camera-a",
                com.camtransfer.catalog.CameraMediaFilterRule(),
                com.camtransfer.download.DownloadTransferMode.ORIGINAL,
                com.camtransfer.download.DownloadCompletionPolicy.DISCONNECT_AFTER_COMPLETION,
            ),
        ))
        assertTrue(CameraRuntimeServiceStartPolicy.requiresCameraForegroundService(
            CameraRuntimeCommand.ConfirmRecovery(UUID.randomUUID()),
        ))
        assertFalse(CameraRuntimeServiceStartPolicy.requiresCameraForegroundService(
            CameraRuntimeCommand.DiscardRecovery(UUID.randomUUID()),
        ))
    }

    @Test
    fun recoveryOfferAndLocalCommitRecoveryNeverClaimConnectedDeviceForeground() {
        val batchID = UUID.randomUUID()
        val offer = CameraRuntimeSnapshot.initial().copy(
            recovery = CameraRecoveryState.OfferAvailable(batchID),
        )
        val local = offer.copy(
            execution = CameraExecutionState.Recovering(batchID, CameraRecoveryKind.LOCAL_COMMIT),
            download = CameraDownloadState.Recovering(batchID),
        )

        assertFalse(CameraRuntimeServicePolicy.decide(offer, hasBoundClients = true).foregroundRequired)
        assertFalse(CameraRuntimeServicePolicy.decide(local, hasBoundClients = true).foregroundRequired)
        assertFalse(CameraRuntimeServicePolicy.decide(local, hasBoundClients = true).holdWifiLock)
    }

    @Test
    fun onlyConfirmedCameraTransferRecoveryClaimsConnectedDeviceForeground() {
        val batchID = UUID.randomUUID()
        val unconfirmed = CameraRuntimeSnapshot.initial().copy(
            recovery = CameraRecoveryState.OfferAvailable(batchID),
        )
        val confirmed = unconfirmed.copy(
            execution = CameraExecutionState.Recovering(batchID, CameraRecoveryKind.CAMERA_TRANSFER),
            recovery = CameraRecoveryState.Reconnecting(batchID),
        )

        assertFalse(CameraRuntimeServicePolicy.decide(unconfirmed, hasBoundClients = false).foregroundRequired)
        assertTrue(CameraRuntimeServicePolicy.decide(confirmed, hasBoundClients = false).foregroundRequired)
    }

    @Test
    fun ordinaryPairingFailureStopsButAwaitingConfirmationStaysForeground() {
        val failed = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.Failed(null, UUID.randomUUID()),
        )
        val awaiting = failed.copy(pairing = CameraPairingState.AWAITING_CONFIRMATION)

        assertFalse(CameraRuntimeServicePolicy.decide(failed, hasBoundClients = false).foregroundRequired)
        assertTrue(CameraRuntimeServicePolicy.decide(failed, hasBoundClients = false).stopSelf)
        assertTrue(CameraRuntimeServicePolicy.decide(awaiting, hasBoundClients = false).foregroundRequired)
        assertFalse(CameraRuntimeServicePolicy.decide(awaiting, hasBoundClients = false).stopSelf)
        assertEquals("等待完成相机配对确认", CameraRuntimeNotificationPolicy.text(awaiting))
    }

    @Test
    fun serviceDisconnectActionsCancelOutOfBandAndNeverReuseJournalKeys() = runBlocking {
        val runtime = RecordingRuntime()

        CameraRuntimeServiceDisconnect.execute(runtime, source = "notification", reason = "notification-action")
        CameraRuntimeServiceDisconnect.execute(runtime, source = "notification", reason = "notification-action")
        CameraRuntimeServiceDisconnect.execute(runtime, source = "service-destroy", reason = "service-destroy")
        CameraRuntimeServiceDisconnect.execute(runtime, source = "service-destroy", reason = "service-destroy")

        assertEquals(4, runtime.cancellationCount)
        assertEquals(4, runtime.envelopes.map { it.idempotencyKey }.distinct().size)
        assertTrue(runtime.envelopes.take(2).all { it.idempotencyKey.startsWith("disconnect-notification:") })
        assertTrue(runtime.envelopes.drop(2).all { it.idempotencyKey.startsWith("disconnect-service-destroy:") })
    }

    private class RecordingRuntime : CameraSessionRuntime {
        override val snapshot = MutableStateFlow(CameraRuntimeSnapshot.initial())
        var cancellationCount = 0
        val envelopes = mutableListOf<CameraRuntimeCommandEnvelope>()

        override fun requestConnectionCancellation() {
            cancellationCount += 1
        }

        override fun bindWifiTransport(binding: com.camtransfer.runtime.CameraWifiTransportBinding) = Unit

        override fun notifyTransportLost(binding: com.camtransfer.runtime.CameraWifiTransportBinding) = Unit

        override suspend fun send(envelope: CameraRuntimeCommandEnvelope): CameraRuntimeCommandResult {
            envelopes += envelope
            return CameraRuntimeCommandResult.Completed(envelope.commandID, "disconnected")
        }

        override fun close() = Unit
    }
}

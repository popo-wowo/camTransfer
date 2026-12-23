package com.camtransfer.viewmodel

import com.camtransfer.runtime.CameraCatalogState
import com.camtransfer.runtime.CameraExecutionState
import com.camtransfer.runtime.CameraRuntimeFailure
import com.camtransfer.runtime.CameraRuntimeSnapshot
import com.camtransfer.runtime.CameraPairingState
import com.camtransfer.runtime.CameraSessionState
import com.camtransfer.runtime.connection.CameraConnectionBarrier
import com.camtransfer.runtime.connection.CameraConnectionExecutionSnapshot
import com.camtransfer.runtime.connection.CameraConnectionFailure
import com.camtransfer.runtime.connection.CameraConnectionFailureKind
import java.io.File
import java.util.UUID
import com.camtransfer.ui.ConnectionFailureActionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRuntimeViewModelTest {
    @Test
    fun transportReadyWhileCatalogLoadsIsNotPresentedAsConnected() {
        val session = com.camtransfer.runtime.CameraSessionIdentity(
            sessionID = UUID.randomUUID(),
            cameraID = "camera-a",
            transport = com.camtransfer.runtime.CameraTransportKind.WIFI_PTP,
            generation = 7,
        )
        val presentation = CameraRuntimeConnectionPresentation.from(
            CameraRuntimeSnapshot.initial().copy(
                execution = CameraExecutionState.CatalogLoading(session, previous = null),
                session = CameraSessionState.TransportReady(session),
                catalog = CameraCatalogState.Loading(session, catalogGeneration = 3),
            ),
            hasRememberedPairing = true,
        )

        assertEquals(ConnectionState.CATALOG_LOADING, presentation.state)
        assertEquals("正在读取相机相册", presentation.statusText)
        assertFalse(presentation.galleryReady)
    }

    @Test
    fun connectionPresentationUsesOnlyAuthoritativeExecutionPhase() {
        val session = com.camtransfer.runtime.CameraSessionIdentity(
            sessionID = UUID.randomUUID(),
            cameraID = "camera-a",
            transport = com.camtransfer.runtime.CameraTransportKind.WIFI_PTP,
            generation = 8,
        )
        val catalog = com.camtransfer.runtime.CameraCatalogIdentity(
            cameraID = session.cameraID,
            sessionID = session.sessionID,
            catalogGeneration = 1,
            snapshotID = UUID.randomUUID(),
        )
        val legacyLooksReady = CameraRuntimeSnapshot.initial().copy(
            session = CameraSessionState.TransportReady(session),
            catalog = CameraCatalogState.PublishedGallerySnapshot(catalog),
            execution = CameraExecutionState.SessionPrepared(session),
        )
        val authoritativeReady = CameraRuntimeSnapshot.initial().copy(
            execution = CameraExecutionState.GalleryReady(session, catalog),
        )

        assertEquals(
            ConnectionState.TRANSPORT_READY,
            CameraRuntimeConnectionPresentation.from(legacyLooksReady, true).state,
        )
        assertEquals(
            ConnectionState.CONNECTED,
            CameraRuntimeConnectionPresentation.from(authoritativeReady, true).state,
        )
    }

    @Test
    fun presentationComesFromRuntimeBarrierAndFirstFailure() {
        val failure = CameraConnectionFailure(
            CameraConnectionFailureKind.WIFI_BINDING_FAILED,
            CameraConnectionBarrier.WIFI_BOUND,
            "wifi bind failed",
        )
        val snapshot = CameraRuntimeSnapshot.initial().copy(
            execution = CameraExecutionState.Failed(
                CameraRuntimeFailure(failure.kind.name, failure.detail),
            ),
            session = CameraSessionState.Connecting(3),
            connection = execution(
                generation = 3,
                barrier = CameraConnectionBarrier.WIFI_BOUND,
                failure = failure,
            ),
        )

        val presentation = CameraRuntimeConnectionPresentation.from(snapshot, hasRememberedPairing = true)

        assertEquals(ConnectionState.ERROR, presentation.state)
        assertEquals(CameraConnectionBarrier.WIFI_BOUND, presentation.currentBarrier)
        assertEquals(4, presentation.planRevision)
        assertEquals(failure, presentation.firstFailure)
        assertFalse(presentation.galleryReady)
    }

    @Test
    fun pageLifecycleAndPresentationDoNotOwnStartupCommandsOrStepLedger() {
        val viewModel = File("src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt").readText()
        val main = File("src/main/java/com/camtransfer/MainActivity.kt").readText()
        val connectScreen = File("src/main/java/com/camtransfer/ui/ConnectScreen.kt").readText()
        val runtimeClient = File("src/main/java/com/camtransfer/runtime/service/CameraRuntimeClient.kt").readText()
        val browseViewModel = File("src/main/java/com/camtransfer/viewmodel/BrowseViewModel.kt").readText()

        assertFalse(viewModel.contains("MutableStateFlow<CameraConnectionStep"))
        assertFalse(viewModel.contains("MutableStateFlow<CameraConnectionIssue"))
        assertFalse(viewModel.contains("galleryConnectionEvent"))
        assertFalse(main.contains("galleryConnectionEvent"))
        assertFalse(connectScreen.contains("onStepStarted"))
        assertFalse(connectScreen.contains("onStepConfirmed"))
        assertFalse(Regex("LaunchedEffect\\([^)]*\\)\\s*\\{[^}]*LoadGallery", RegexOption.DOT_MATCHES_ALL).containsMatchIn(main))
        assertFalse(Regex("LaunchedEffect\\([^)]*\\)\\s*\\{[^}]*\\.connect\\(", RegexOption.DOT_MATCHES_ALL).containsMatchIn(main))
        assertFalse(runtimeClient.contains("CameraGallerySession"))
        assertFalse(runtimeClient.contains("gallerySession"))
        assertFalse(viewModel.contains("gallerySession"))
        assertFalse(main.contains("gallerySession"))
        assertFalse(browseViewModel.contains("CameraGallerySession"))
    }

    @Test
    fun mainActivityOwnsOneActivityScopedRuntimeViewModelAndForwardsLifecycle() {
        val main = File("src/main/java/com/camtransfer/MainActivity.kt").readText()
        val viewModel = File("src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt").readText()

        assertTrue(main.contains("private val runtimeViewModel by viewModels<CameraRuntimeViewModel>()"))
        assertTrue(main.contains("CamTransferApp(runtimeVM = runtimeViewModel"))
        assertTrue(main.contains("override fun onStart()"))
        assertTrue(main.contains("runtimeViewModel.setAppForeground(true)"))
        assertTrue(main.contains("override fun onStop()"))
        assertTrue(main.contains("runtimeViewModel.setAppForeground(false)"))
        assertFalse(main.contains("val runtimeVM: CameraRuntimeViewModel = viewModel()"))
        assertTrue(viewModel.contains("fun setAppForeground(isForeground: Boolean)"))
        assertTrue(viewModel.contains("client.setAppForeground(isForeground)"))
        assertFalse(viewModel.contains("DefaultCameraSessionRuntime"))
    }

    @Test
    fun quickDownloadIntegrationUsesPersistedRuleEntryPolicyAndUnifiedRuntimeCommand() {
        val source = File("src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt").readText()

        assertTrue(source.contains("QuickDownloadRuleStore"))
        assertTrue(source.contains("QuickDownloadEntryPolicy.action"))
        assertTrue(source.contains("QuickDownloadSubmissionAdapter"))
        assertTrue(source.contains("quickDownloadSubmissionAdapter.submit"))
        assertTrue(source.contains("if (!quickDownloadRuleStore.save(rule)) return false"))
        assertTrue(source.contains("CameraRuntimeCommand.StartQuickDownload"))
        assertFalse(source.contains("DownloadBatchRequest"))
    }

    @Test
    fun typedFirstFailureMapsToUserFacingIssueInsteadOfNull() {
        val failure = CameraConnectionFailure(
            CameraConnectionFailureKind.GALLERY_BOOTSTRAP_FAILED,
            CameraConnectionBarrier.GALLERY_SESSION_PREPARED,
            "gallery bootstrap failed",
        )
        val presentation = CameraRuntimeConnectionPresentation.from(
            CameraRuntimeSnapshot.initial().copy(
                session = CameraSessionState.Connecting(2),
                connection = execution(2, CameraConnectionBarrier.GALLERY_SESSION_PREPARED, failure),
            ),
            hasRememberedPairing = false,
        )

        assertEquals(com.camtransfer.service.CameraConnectionFailure.GalleryLoadFailed, presentation.connectionIssue?.failure)
    }

    @Test
    fun failedPairingStartupUsesTypedSnapshotIssueInsteadOfGuessingFromNullIdentity() {
        val issue = com.camtransfer.service.CameraConnectionIssue.pairingRegistrationOutOfSync("X-T5")
        val presentation = CameraRuntimeConnectionPresentation.from(
            CameraRuntimeSnapshot.initial().copy(
                execution = CameraExecutionState.Failed(
                    CameraRuntimeFailure("PAIRING_FAILED", issue.detail),
                ),
                session = CameraSessionState.Failed(identity = null, issueID = UUID.randomUUID()),
                startupIssue = issue,
            ),
            hasRememberedPairing = false,
        )

        assertEquals(ConnectionState.ERROR, presentation.state)
        assertEquals(issue, presentation.connectionIssue)
    }

    @Test
    fun wifiAndPtpFailuresMapToSpecificPrimaryActions() {
        val wifi = CameraRuntimeConnectionPresentation.from(
            CameraRuntimeSnapshot.initial().copy(
                session = CameraSessionState.Connecting(2),
                connection = execution(
                    2,
                    CameraConnectionBarrier.WIFI_BOUND,
                    CameraConnectionFailure(
                        CameraConnectionFailureKind.WIFI_BINDING_FAILED,
                        CameraConnectionBarrier.WIFI_BOUND,
                        "wifi failed",
                    ),
                ),
            ),
            hasRememberedPairing = true,
        )
        val ptp = CameraRuntimeConnectionPresentation.from(
            CameraRuntimeSnapshot.initial().copy(
                session = CameraSessionState.Connecting(3),
                connection = execution(
                    3,
                    CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
                    CameraConnectionFailure(
                        CameraConnectionFailureKind.PTP_INIT_REJECTED,
                        CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
                        "ptp failed",
                    ),
                ),
            ),
            hasRememberedPairing = true,
        )

        assertEquals(com.camtransfer.service.CameraConnectionFailure.WifiJoinTimeout, wifi.connectionIssue?.failure)
        assertEquals(com.camtransfer.service.CameraConnectionAction.RetryConnection, wifi.connectionIssue?.primaryAction)
        assertEquals(com.camtransfer.service.CameraConnectionFailure.PtpNotReady, ptp.connectionIssue?.failure)
        assertEquals(com.camtransfer.service.CameraConnectionAction.ResetConnection, ptp.connectionIssue?.primaryAction)
    }

    @Test
    fun terminalTaxonomyNeverUsesGenericRetryForUnsupportedIdentityCleanupOrStaleState() {
        val cases = listOf(
            CameraConnectionFailureKind.UNSUPPORTED_COMPATIBILITY to CameraConnectionBarrier.IDENTITY_RESOLVED,
            CameraConnectionFailureKind.IDENTITY_MISMATCH to CameraConnectionBarrier.IDENTITY_RESOLVED,
            CameraConnectionFailureKind.CLEANUP_INCOMPLETE to CameraConnectionBarrier.PREPARED_CAMERA_SESSION,
            CameraConnectionFailureKind.STALE_GENERATION to CameraConnectionBarrier.DISCOVERING,
        )

        cases.forEachIndexed { index, (kind, barrier) ->
            val presentation = CameraRuntimeConnectionPresentation.from(
                CameraRuntimeSnapshot.initial().copy(
                    session = CameraSessionState.Connecting(index + 1L),
                    connection = execution(
                        index + 1L,
                        barrier,
                        CameraConnectionFailure(kind, barrier, "$kind failure"),
                    ),
                ),
                hasRememberedPairing = true,
            )
            assertNotEquals(
                "$kind must not offer generic retry",
                com.camtransfer.service.CameraConnectionAction.RetryStep,
                presentation.connectionIssue?.primaryAction,
            )
        }
    }

    @Test
    fun pairingAuthorizationCancellationAndStaleFailuresHaveIntentionalActions() {
        val expected = mapOf(
            CameraConnectionFailureKind.PAIRING_REJECTED to com.camtransfer.service.CameraConnectionAction.ConfirmCameraPairingMode,
            CameraConnectionFailureKind.BLE_CONNECTION_FAILED to com.camtransfer.service.CameraConnectionAction.RetryConnection,
            CameraConnectionFailureKind.TIMEOUT to com.camtransfer.service.CameraConnectionAction.RetryConnection,
            CameraConnectionFailureKind.TRANSFER_AUTHORIZATION_MISSING to com.camtransfer.service.CameraConnectionAction.ConfirmCameraReady,
            CameraConnectionFailureKind.CANCELLED to com.camtransfer.service.CameraConnectionAction.RetryStep,
            CameraConnectionFailureKind.STALE_GENERATION to com.camtransfer.service.CameraConnectionAction.ResetConnection,
        )

        expected.forEach { (kind, action) ->
            val barrier = when (kind) {
                CameraConnectionFailureKind.PAIRING_REJECTED -> CameraConnectionBarrier.PAIRED_OR_RECONNECTED
                CameraConnectionFailureKind.TRANSFER_AUTHORIZATION_MISSING -> CameraConnectionBarrier.TRANSFER_AUTHORIZED
                else -> CameraConnectionBarrier.DISCOVERING
            }
            val presentation = CameraRuntimeConnectionPresentation.from(
                CameraRuntimeSnapshot.initial().copy(
                    session = CameraSessionState.Connecting(1),
                    connection = execution(1, barrier, CameraConnectionFailure(kind, barrier, "failure")),
                ),
                hasRememberedPairing = false,
            )
            assertEquals(action, presentation.connectionIssue?.primaryAction)
        }
    }

    @Test
    fun transportLossOffersRememberedReconnectWithoutResettingPairing() {
        val presentation = CameraRuntimeConnectionPresentation.from(
            CameraRuntimeSnapshot.initial().copy(
                session = CameraSessionState.Connecting(1),
                connection = execution(
                    1,
                    CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED,
                    CameraConnectionFailure(
                        CameraConnectionFailureKind.TRANSPORT_LOST,
                        CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED,
                        "camera Wi-Fi transport was lost",
                    ),
                ),
            ),
            hasRememberedPairing = true,
        )

        assertEquals(
            com.camtransfer.service.CameraConnectionAction.RetryConnection,
            presentation.connectionIssue?.primaryAction,
        )
    }

    @Test
    fun pairingScanImmediatelyReplacesAnEarlierFailurePresentation() {
        val failedExecution = execution(
            generation = 3,
            barrier = CameraConnectionBarrier.DISCOVERING,
            failure = CameraConnectionFailure(
                CameraConnectionFailureKind.BLE_DISCOVERY_FAILED,
                CameraConnectionBarrier.DISCOVERING,
                "old discovery failure",
            ),
        )
        val presentation = CameraRuntimeConnectionPresentation.from(
            CameraRuntimeSnapshot.initial().copy(
                session = CameraSessionState.Failed(null, UUID.randomUUID()),
                pairing = CameraPairingState.SCANNING,
                connection = failedExecution,
                startupIssue = com.camtransfer.service.CameraConnectionIssue.cameraPairingModeRequired(),
            ),
            hasRememberedPairing = false,
        )

        assertEquals(ConnectionState.SCANNING, presentation.state)
        assertEquals("正在发现相机", presentation.statusText)
        assertNull(presentation.connectionIssue)
        assertNull(presentation.error)
    }

    @Test
    fun connectionIntentAdmissionKeepsOneStableAttemptUntilCompletion() {
        val tokens = ArrayDeque(listOf("attempt-1", "attempt-2"))
        val admission = CameraConnectionIntentAdmission { tokens.removeFirst() }

        val first = admission.begin()

        assertEquals("attempt-1", first)
        assertNull(admission.begin())
        assertTrue(admission.isActive)
        assertFalse(admission.finish("not-the-active-attempt"))
        assertTrue(admission.isActive)
        assertTrue(admission.finish(requireNotNull(first)))
        assertFalse(admission.isActive)
        assertEquals("attempt-2", admission.begin())
    }

    @Test
    fun disconnectIntentCanOnlyBeConsumedOnceUntilANewConnectionAttemptStarts() {
        val tokens = ArrayDeque(listOf("disconnect-1", "disconnect-2"))
        val keys = CameraDisconnectIntentKeys { tokens.removeFirst() }

        assertEquals("disconnect-user:disconnect-1", keys.take("disconnect-user"))
        assertNull(keys.take("disconnect-user"))

        keys.beginNewConnectionAttempt()

        assertEquals("disconnect-user:disconnect-2", keys.take("disconnect-user"))
        assertNull(keys.take("disconnect-user"))
    }

    @Test
    fun galleryEntryReusesCurrentSessionInsteadOfReplacingIt() {
        val identity = com.camtransfer.runtime.CameraSessionIdentity(
            sessionID = UUID.randomUUID(),
            cameraID = "camera-a",
            transport = com.camtransfer.runtime.CameraTransportKind.WIFI_PTP,
            generation = 3,
        )
        val catalog = com.camtransfer.runtime.CameraCatalogIdentity(
            cameraID = identity.cameraID,
            sessionID = identity.sessionID,
            catalogGeneration = 2,
            snapshotID = UUID.randomUUID(),
        )

        assertEquals(
            CameraGalleryEntryAction.NONE,
            CameraGalleryEntryPolicy.action(
                CameraRuntimeSnapshot.initial().copy(
                    execution = CameraExecutionState.GalleryReady(identity, catalog),
                    session = CameraSessionState.TransportReady(identity),
                    catalog = CameraCatalogState.PublishedGallerySnapshot(catalog),
                ),
                cameraID = "camera-a",
            ),
        )
        assertEquals(
            CameraGalleryEntryAction.LOAD_GALLERY,
            CameraGalleryEntryPolicy.action(
                CameraRuntimeSnapshot.initial().copy(
                    execution = CameraExecutionState.SessionPrepared(identity),
                    session = CameraSessionState.TransportReady(identity),
                    catalog = CameraCatalogState.Absent,
                ),
                cameraID = "camera-a",
            ),
        )
        assertEquals(
            CameraGalleryEntryAction.CONNECT_AND_LOAD,
            CameraGalleryEntryPolicy.action(CameraRuntimeSnapshot.initial(), cameraID = "camera-a"),
        )
        assertEquals(
            CameraGalleryEntryAction.PAIR,
            CameraGalleryEntryPolicy.action(CameraRuntimeSnapshot.initial(), cameraID = null),
        )
    }

    @Test
    fun rememberedDirectReconnectIsNotPresentedAsFreshCameraDiscovery() {
        val presentation = CameraRuntimeConnectionPresentation.from(
            CameraRuntimeSnapshot.initial().copy(
                execution = CameraExecutionState.Connecting(4),
                session = CameraSessionState.Connecting(4),
                connection = execution(4, CameraConnectionBarrier.DISCOVERING, failure = null),
            ),
            hasRememberedPairing = true,
        )

        assertEquals(ConnectionState.CONNECTING_BLE, presentation.state)
        assertEquals("正在直连已配对相机", presentation.statusText)
    }

    @Test
    fun connectStartsPairingImmediatelyAndDoesNotRouteThroughASecondPreparationAction() {
        val viewModel = File("src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt").readText()
        val connectScreen = File("src/main/java/com/camtransfer/ui/ConnectScreen.kt").readText()

        assertTrue(viewModel.contains("private val connectionIntentAdmission = CameraConnectionIntentAdmission()"))
        assertTrue(viewModel.contains("submitConnect(pairWhenMissing = _pairedCameras.value.isEmpty())"))
        assertFalse(viewModel.contains("CameraPairingPreflightGate"))
        assertFalse(connectScreen.contains("CameraConnectionAction.ConfirmCameraPairingMode -> viewModel.confirmPairingModeAndConnect()"))
        assertTrue(connectScreen.contains("CameraConnectionAction.ConfirmCameraReady -> viewModel.confirmCameraPairingSucceeded()"))
        assertFalse(connectScreen.contains("CameraConnectionAction.ConfirmWifiJoined"))
        assertTrue(connectScreen.contains("CameraConnectionAction.ConfirmCameraPairingMode -> viewModel.connect()"))
        assertFalse(viewModel.contains("runConnectAndLoadGallery(CameraRuntimeCommand.ConfirmPairingAndConnect"))
        assertTrue(viewModel.contains("client.send(\n                CameraRuntimeCommand.ResetPairing"))
        assertFalse(viewModel.contains("pairingStore.clear()"))
        assertFalse(viewModel.contains("pairingStore::remove"))
    }

    private fun execution(
        generation: Long,
        barrier: CameraConnectionBarrier,
        failure: CameraConnectionFailure?,
    ) = CameraConnectionExecutionSnapshot(
        connectionSessionID = UUID.randomUUID(),
        generation = generation,
        planID = "plan",
        planRevision = 4,
        revisionHistory = emptyList(),
        matchedRuleID = "rule",
        completedBarriers = emptySet(),
        evidence = emptyMap(),
        currentBarrier = barrier,
        firstFailure = failure,
    )
}

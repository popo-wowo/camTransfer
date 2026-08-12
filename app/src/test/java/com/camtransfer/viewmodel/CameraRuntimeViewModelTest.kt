package com.camtransfer.viewmodel

import com.camtransfer.runtime.CameraCatalogState
import com.camtransfer.runtime.CameraRuntimeSnapshot
import com.camtransfer.runtime.CameraSessionState
import com.camtransfer.runtime.connection.CameraConnectionBarrier
import com.camtransfer.runtime.connection.CameraConnectionExecutionSnapshot
import com.camtransfer.runtime.connection.CameraConnectionFailure
import com.camtransfer.runtime.connection.CameraConnectionFailureKind
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CameraRuntimeViewModelTest {
    @Test
    fun presentationComesFromRuntimeBarrierAndFirstFailure() {
        val failure = CameraConnectionFailure(
            CameraConnectionFailureKind.WIFI_BINDING_FAILED,
            CameraConnectionBarrier.WIFI_BOUND,
            "wifi bind failed",
        )
        val snapshot = CameraRuntimeSnapshot.initial().copy(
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

        assertFalse(viewModel.contains("MutableStateFlow<CameraConnectionStep"))
        assertFalse(viewModel.contains("MutableStateFlow<CameraConnectionIssue"))
        assertFalse(viewModel.contains("galleryConnectionEvent"))
        assertFalse(main.contains("galleryConnectionEvent"))
        assertFalse(connectScreen.contains("onStepStarted"))
        assertFalse(connectScreen.contains("onStepConfirmed"))
        assertFalse(Regex("LaunchedEffect\\([^)]*\\)\\s*\\{[^}]*LoadGallery", RegexOption.DOT_MATCHES_ALL).containsMatchIn(main))
        assertFalse(Regex("LaunchedEffect\\([^)]*\\)\\s*\\{[^}]*\\.connect\\(", RegexOption.DOT_MATCHES_ALL).containsMatchIn(main))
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
    fun failedPairingStartupWithoutExecutionStillHasGenericUserAction() {
        val presentation = CameraRuntimeConnectionPresentation.from(
            CameraRuntimeSnapshot.initial().copy(
                session = CameraSessionState.Failed(identity = null, issueID = UUID.randomUUID()),
            ),
            hasRememberedPairing = false,
        )

        assertEquals(ConnectionState.ERROR, presentation.state)
        assertEquals(com.camtransfer.service.CameraConnectionFailure.Unknown, presentation.connectionIssue?.failure)
        assertEquals(com.camtransfer.service.CameraConnectionAction.RetryStep, presentation.connectionIssue?.primaryAction)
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
        assertEquals(com.camtransfer.service.CameraConnectionAction.ConfirmWifiJoined, wifi.connectionIssue?.primaryAction)
        assertEquals(com.camtransfer.service.CameraConnectionFailure.PtpNotReady, ptp.connectionIssue?.failure)
        assertEquals(com.camtransfer.service.CameraConnectionAction.ResetConnection, ptp.connectionIssue?.primaryAction)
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

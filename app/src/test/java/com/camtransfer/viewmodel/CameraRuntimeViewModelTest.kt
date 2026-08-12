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

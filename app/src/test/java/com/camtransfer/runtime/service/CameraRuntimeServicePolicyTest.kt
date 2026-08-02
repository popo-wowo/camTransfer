package com.camtransfer.runtime.service

import com.camtransfer.runtime.CameraCatalogState
import com.camtransfer.runtime.CameraDownloadState
import com.camtransfer.runtime.CameraRuntimeSnapshot
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraSessionState
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.ForegroundExecutionState
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRuntimeServicePolicyTest {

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
}

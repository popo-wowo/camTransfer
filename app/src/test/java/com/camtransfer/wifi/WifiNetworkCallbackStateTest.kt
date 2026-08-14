package com.camtransfer.wifi

import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.CameraWifiTransportBinding
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class WifiNetworkCallbackStateTest {
    @Test
    fun linkPropertiesArrivingBeforeAvailableAreRetainedForTheSameNetwork() {
        val state = WifiNetworkCallbackState()

        assertFalse(state.onLinkPropertiesChanged(networkHandle = 41L, hasCameraRoute = true))
        assertTrue(state.onAvailable(networkHandle = 41L))
    }

    @Test
    fun linkPropertiesArrivingAfterAvailableCompleteRouteReadiness() {
        val state = WifiNetworkCallbackState()

        assertFalse(state.onAvailable(networkHandle = 42L))
        assertTrue(state.onLinkPropertiesChanged(networkHandle = 42L, hasCameraRoute = true))
    }

    @Test
    fun losingCurrentNetworkReturnsTypedLossAndClearsCurrentState() {
        val state = WifiNetworkCallbackState()
        val identity = CameraSessionIdentity(UUID.randomUUID(), "camera-a", CameraTransportKind.WIFI_PTP, 3)
        state.onAvailable(networkHandle = 43L)
        assertEquals(
            CameraWifiTransportBinding(identity, 43L),
            state.bindTransport(identity, networkHandle = 43L),
        )

        val event = state.onLost(networkHandle = 43L)

        assertEquals(CameraWifiTransportBinding(identity, 43L), (event as WifiTransportEvent.Lost).binding)
        assertFalse(state.hasCurrentNetwork())
        assertNull(state.onLost(networkHandle = 43L))
    }

    @Test
    fun losingUnrelatedNetworkDoesNotClearCurrentState() {
        val state = WifiNetworkCallbackState()
        state.onAvailable(networkHandle = 44L)

        assertNull(state.onLost(networkHandle = 45L))
        assertTrue(state.hasCurrentNetwork())
    }

    @Test
    fun existingNetworkRequiresSiteLocalCameraRoute() {
        assertFalse(
            CameraWifiRoutePolicy.hasCameraRoute(
                listOf(InetAddress.getByName("8.8.8.8")),
            ),
        )
        assertTrue(
            CameraWifiRoutePolicy.hasCameraRoute(
                listOf(InetAddress.getByName("192.168.0.2")),
            ),
        )
    }

    @Test
    fun existingNetworkRequiresBothCameraRouteAndProcessBinding() {
        val cameraRoute = listOf(InetAddress.getByName("192.168.0.2"))

        assertFalse(CameraWifiRoutePolicy.isReady(cameraRoute, processBound = false))
        assertTrue(CameraWifiRoutePolicy.isReady(cameraRoute, processBound = true))
    }
}

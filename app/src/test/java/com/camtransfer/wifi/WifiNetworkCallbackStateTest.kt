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
    fun routeAndAvailabilityMustWaitForTargetCapabilityEvidence() {
        val state = WifiNetworkCallbackState()
        state.onAvailable(51L)
        state.onLinkPropertiesChanged(51L, true)
        assertFalse(state.isReady(51L))
        assertTrue(state.onCapabilitiesChanged(51L, matchesTarget = true))
        assertTrue(state.isReady(51L))
        assertFalse(state.onCapabilitiesChanged(51L, matchesTarget = false))
        assertFalse(state.isReady(51L))
    }

    @Test
    fun capabilityAndRouteBeforeAvailabilityCanCompleteTheSameNetwork() {
        val state = WifiNetworkCallbackState()
        assertFalse(state.onCapabilitiesChanged(52L, matchesTarget = true))
        state.onLinkPropertiesChanged(52L, true)
        state.onAvailable(52L)
        assertTrue(state.isReady(52L))
        assertFalse(state.isReady(53L))
        state.onLost(52L)
        assertFalse(state.isReady(52L))
    }

    @Test
    fun retiringRequestIgnoresEveryLateCallback() {
        val state = WifiNetworkCallbackState()
        state.onAvailable(54L)
        state.onCapabilitiesChanged(54L, matchesTarget = true)
        state.onLinkPropertiesChanged(54L, true)
        state.close()
        assertFalse(state.onAvailable(54L))
        assertFalse(state.onCapabilitiesChanged(54L, matchesTarget = true))
        assertFalse(state.onLinkPropertiesChanged(54L, true))
        assertFalse(state.isReady(54L))
        assertFalse(state.hasCurrentNetwork())
        assertNull(state.onLost(54L))
    }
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
        state.onCapabilitiesChanged(43L, true)
        state.onLinkPropertiesChanged(43L, true)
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
        assertFalse(CameraWifiRoutePolicy.hasCameraRoute(listOf(InetAddress.getByName("fec0::2"))))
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

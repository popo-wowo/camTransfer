package com.camtransfer.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.CameraWifiTransportBinding
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowWifiInfo
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class WifiConnectorLifecycleTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val shadow = shadowOf(cm)
    private val configuration = CameraVendorWifiNetworkConfiguration("CAMERA", "12345678", false)

    private fun setupNetwork(ssid: String?): Pair<Network, NetworkCapabilities> {
        shadow.clearAllNetworks()
        shadow.setNetworkCallbacksEnabled(false)
        val network = ShadowNetwork.newInstance(71)
        val capabilities = NetworkCapabilities()
        shadowOf(capabilities).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        if (ssid != null) {
            val info = ShadowWifiInfo.newInstance()
            shadowOf(info).setSSID(ssid)
            shadowOf(capabilities).setTransportInfo(info)
        }
        shadow.setNetworkCapabilities(network, capabilities)
        val address = ReflectionHelpers.callConstructor(LinkAddress::class.java,
            ClassParameter.from(InetAddress::class.java, InetAddress.getByName("192.168.0.2")),
            ClassParameter.from(Int::class.javaPrimitiveType!!, 24))
        val properties = LinkProperties()
        ReflectionHelpers.callInstanceMethod<Boolean>(properties, "addLinkAddress",
            ClassParameter.from(LinkAddress::class.java, address))
        shadow.setLinkProperties(network, properties)
        return network to capabilities
    }

    @Test
    fun currentLossKeepsTheInstalledSessionIdentity() = runBlocking {
        val (network, capabilities) = setupNetwork("CAMERA")
        val events = mutableListOf<WifiTransportEvent>()
        val connector = WifiConnector(context, events::add)
        val result = async(start = CoroutineStart.UNDISPATCHED) { connector.connect(configuration) }
        val callback = shadow.networkCallbacks.single()
        callback.onAvailable(network)
        callback.onCapabilitiesChanged(network, capabilities)
        callback.onLinkPropertiesChanged(network, cm.getLinkProperties(network)!!)
        result.await()
        val identity = CameraSessionIdentity(UUID.randomUUID(), "camera-a", CameraTransportKind.WIFI_PTP, 7)
        assertEquals(CameraWifiTransportBinding(identity, network.networkHandle), connector.bindTransportSession(identity))
        callback.onLost(network)
        callback.onLost(network)
        assertEquals(listOf(WifiTransportEvent.Lost(CameraWifiTransportBinding(identity, network.networkHandle))), events)
        assertNull(connector.connectedNetwork)
        connector.disconnect()
    }

    @Test
    fun unrelatedNetworkLossDoesNotFailTheCurrentRequest() = runBlocking {
        val (network, capabilities) = setupNetwork("CAMERA")
        val connector = WifiConnector(context)
        val result = async(start = CoroutineStart.UNDISPATCHED) { connector.connect(configuration) }
        val callback = shadow.networkCallbacks.single()
        callback.onAvailable(network)
        callback.onLost(ShadowNetwork.newInstance(72))
        callback.onCapabilitiesChanged(network, capabilities)
        callback.onLinkPropertiesChanged(network, cm.getLinkProperties(network)!!)
        assertEquals(network, result.await())
        connector.disconnect()
    }

    @Test
    fun availableAndRouteDoNotBindUntilCapabilitiesConfirmTarget() = runBlocking {
        val (network, capabilities) = setupNetwork("CAMERA")
        val connector = WifiConnector(context)
        val result = async(start = CoroutineStart.UNDISPATCHED) { connector.connect(configuration) }
        val callback = shadow.networkCallbacks.single()
        callback.onAvailable(network)
        callback.onLinkPropertiesChanged(network, cm.getLinkProperties(network)!!)
        assertNull(cm.boundNetworkForProcess)
        assertNull(connector.connectedNetwork)
        callback.onCapabilitiesChanged(network, capabilities)
        assertEquals(network, result.await())
        assertEquals(network, cm.boundNetworkForProcess)
        connector.disconnect()
        callback.onAvailable(network)
        callback.onCapabilitiesChanged(network, capabilities)
        callback.onLinkPropertiesChanged(network, cm.getLinkProperties(network)!!)
        assertNull(cm.boundNetworkForProcess)
        assertNull(connector.connectedNetwork)
    }

    @Test
    fun wrongCapabilityIdentityNeverBindsAndReleasesRequest() = runBlocking {
        val (network, capabilities) = setupNetwork("OTHER")
        val connector = WifiConnector(context)
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { connector.connect(configuration) }
        }
        val callback = shadow.networkCallbacks.single()
        callback.onAvailable(network)
        callback.onLinkPropertiesChanged(network, cm.getLinkProperties(network)!!)
        callback.onCapabilitiesChanged(network, capabilities)
        assertTrue(result.await().isFailure)
        assertNull(cm.boundNetworkForProcess)
        assertTrue(shadow.networkCallbacks.isEmpty())
    }

    @Test
    fun cancellationRetiresRequestBeforeLateAvailability() = runBlocking {
        val (network, capabilities) = setupNetwork(null)
        val connector = WifiConnector(context)
        val result = async(start = CoroutineStart.UNDISPATCHED) { connector.connect(configuration) }
        val callback = shadow.networkCallbacks.single()
        result.cancel()
        result.join()
        callback.onAvailable(network)
        callback.onCapabilitiesChanged(network, capabilities)
        assertTrue(shadow.networkCallbacks.isEmpty())
        assertNull(cm.boundNetworkForProcess)
        assertNull(connector.connectedNetwork)
    }

    @Test
    fun lostCandidateCannotBePublishedAfterReadiness() = runBlocking {
        val (network, capabilities) = setupNetwork("CAMERA")
        val connector = WifiConnector(context)
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { connector.connect(configuration) }
        }
        val callback = shadow.networkCallbacks.single()
        callback.onAvailable(network)
        callback.onCapabilitiesChanged(network, capabilities)
        callback.onLinkPropertiesChanged(network, cm.getLinkProperties(network)!!)
        callback.onLost(network)
        assertTrue(result.await().isFailure)
        assertNull(cm.boundNetworkForProcess)
        assertNull(connector.connectedNetwork)
        assertTrue(shadow.networkCallbacks.isEmpty())
    }

    @Test
    fun unavailableReleasesRequestAndIgnoresLateCallbacks() = runBlocking {
        val (network, capabilities) = setupNetwork("CAMERA")
        val connector = WifiConnector(context)
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { connector.connect(configuration) }
        }
        val callback = shadow.networkCallbacks.single()
        callback.onUnavailable()
        assertTrue(result.await().isFailure)
        callback.onAvailable(network)
        callback.onCapabilitiesChanged(network, capabilities)
        assertNull(cm.boundNetworkForProcess)
        assertTrue(shadow.networkCallbacks.isEmpty())
    }

    @Test
    fun previousCallbackCannotUnbindNextConnection() = runBlocking {
        val (network, capabilities) = setupNetwork("CAMERA")
        val connector = WifiConnector(context)
        val first = async(start = CoroutineStart.UNDISPATCHED) { connector.connect(configuration) }
        val retired = shadow.networkCallbacks.single()
        first.cancel()
        first.join()
        val second = async(start = CoroutineStart.UNDISPATCHED) { connector.connect(configuration) }
        val current = shadow.networkCallbacks.single()
        current.onAvailable(network)
        current.onCapabilitiesChanged(network, capabilities)
        current.onLinkPropertiesChanged(network, cm.getLinkProperties(network)!!)
        assertEquals(network, second.await())
        retired.onLost(network)
        retired.onAvailable(network)
        retired.onUnavailable()
        assertEquals(network, cm.boundNetworkForProcess)
        assertEquals(network, connector.connectedNetwork)
        connector.disconnect()
    }

    @Test
    @Config(sdk = [29, 31])
    fun exactRequestWithRedactedIdentityStillNeedsCapabilitiesAndRoute() = runBlocking {
        val (network, capabilities) = setupNetwork(null)
        val connector = WifiConnector(context)
        val result = async(start = CoroutineStart.UNDISPATCHED) { connector.connect(configuration) }
        val callback = shadow.networkCallbacks.single()
        callback.onAvailable(network)
        callback.onCapabilitiesChanged(network, capabilities)
        assertNull(cm.boundNetworkForProcess)
        callback.onLinkPropertiesChanged(network, cm.getLinkProperties(network)!!)
        assertEquals(network, result.await())
        assertTrue(connector.evidenceFor(configuration).exactTarget)
        connector.disconnect()
    }
}

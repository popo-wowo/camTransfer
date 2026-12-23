package com.camtransfer.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.LinkProperties
import android.net.InetAddresses
import android.net.MacAddress
import android.os.Build
import android.net.RouteInfo
import android.os.PatternMatcher
import android.os.SystemClock
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.camtransfer.protocol.CameraVendorConst
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraWifiTransportBinding
import com.camtransfer.service.DiagnosticLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetAddress

private const val TAG = "WifiConnector"

/** A resource can release only the request that it created, even when a Network is reused. */
class WifiRequestToken

class WifiConnector(
    private val context: Context,
    onTransportEvent: (WifiTransportEvent) -> Unit = {},
) {

    private var onTransportEvent: (WifiTransportEvent) -> Unit = onTransportEvent

    fun setTransportEventListener(listener: (WifiTransportEvent) -> Unit) {
        onTransportEvent = listener
    }

    private var network: Network? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var callbackState: WifiNetworkCallbackState? = null
    private var exactRequestProvenance = false
    private var targetIdentity: CurrentWifiIdentity? = null
    private var owner: WifiRequestToken? = null
    private var retainedRequest: ConnectivityManager.NetworkCallback? = null
    private val connectionLock = Any()

    val connectedNetwork: Network? get() = synchronized(connectionLock) { network }

    fun evidenceFor(
        configuration: CameraVendorWifiNetworkConfiguration,
        network: Network = requireNotNull(connectedNetwork) { "camera WiFi is not connected" },
        socketLocalIp: String? = null,
        cameraHost: String = CameraVendorConst.DEFAULT_CAMERA_IP,
        token: WifiRequestToken? = null,
    ): WifiConnectionEvidence = synchronized(connectionLock) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = cm.getNetworkCapabilities(network)
        val info = capabilities?.transportInfo as? WifiInfo
        val addresses = CameraWifiRoutePolicy.routeAddresses(cm.getLinkProperties(network), cameraHost)
        val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)
        val current = this.network == network && (token == null || token === owner) &&
            targetIdentity == CurrentWifiIdentity(configuration.ssid, configuration.bssid) &&
            callbackState?.isReady(network.networkHandle) == true
        val networkBound = cm.boundNetworkForProcess == network
        val exactTarget = current && networkBound && addresses.isNotEmpty() &&
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
            CameraVendorWifiJoinEvidencePolicy.matchesNetworkIdentity(
                configuration.ssid, configuration.bssid, info?.ssid, info?.bssid,
                deliveredByExactRequest = exactRequestProvenance,
                trustedCurrentNetwork = !exactRequestProvenance &&
                    alreadyConnectedCameraWifi(cm, wifiManager, configuration) == network,
            )
        val local = addresses.firstOrNull { it == socketLocalIp }
        val socketVerified = exactTarget && local != null
        DiagnosticLog.append(
            context,
            TAG,
            "WiFi evidence exactTarget=$exactTarget routePresent=${addresses.isNotEmpty()} networkBound=$networkBound " +
                "requestProvenance=$exactRequestProvenance socketVerified=$socketVerified",
        )
        WifiConnectionEvidence(
            ssid = if (exactTarget) configuration.ssid else "",
            bssid = info?.bssid?.takeUnless { it == "02:00:00:00:00:00" },
            networkHandleDigest = CameraVendorWifiJoinEvidencePolicy.networkHandleDigest(network.networkHandle),
            routeAddress = local ?: addresses.firstOrNull().orEmpty(),
            exactTarget = exactTarget,
            socketBoundToTargetNetwork = socketVerified,
        )
    }

    suspend fun connect(
        configuration: CameraVendorWifiNetworkConfiguration,
        timeoutMs: Long = 30_000,
        token: WifiRequestToken = WifiRequestToken(),
    ): Network {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)
        synchronized(connectionLock) {
            disconnect()
            owner = token
            targetIdentity = CurrentWifiIdentity(configuration.ssid, configuration.bssid)
        }
        return try {
            connectOwned(cm, wifiManager, configuration, timeoutMs, token)
        } catch (failure: Throwable) {
            try { disconnect(token) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private suspend fun connectOwned(
        cm: ConnectivityManager,
        wifiManager: WifiManager?,
        configuration: CameraVendorWifiNetworkConfiguration,
        timeoutMs: Long,
        token: WifiRequestToken,
    ): Network {
        synchronized(connectionLock) {
            check(owner === token) { "WiFi request retired" }
            bindExisting(cm, wifiManager, configuration)?.let { return it }
        }

        var exactBssidApplied = configuration.bssid == null
        val builder = WifiNetworkSpecifier.Builder()
            .setSsidPattern(PatternMatcher(configuration.ssid, PatternMatcher.PATTERN_LITERAL))
            .setWpa2Passphrase(configuration.passphrase)
        if (configuration.isHidden) {
            builder.setIsHiddenSsid(true)
        }
        configuration.bssid?.let { bssid ->
            val target = runCatching { MacAddress.fromString(bssid) }.getOrNull()
            builder.setBssid(requireNotNull(target) { "Invalid target WiFi BSSID" })
            exactBssidApplied = true
        }
        val specifier = builder.build()
        val requestHasExactIdentity = CameraVendorWifiJoinEvidencePolicy.hasExactRequestProvenance(
            exactSsidApplied = true,
            expectedBssid = configuration.bssid,
            exactBssidApplied = exactBssidApplied,
        )

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val deferred = CompletableDeferred<Network>()
        val callbackState = WifiNetworkCallbackState()
        val requestStartMs = SystemClock.elapsedRealtime()

        fun elapsedMs(): Long = SystemClock.elapsedRealtime() - requestStartMs

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(net: Network) {
                synchronized(connectionLock) {
                    if (callback !== this || (network != null && network != net)) return
                    Log.d(TAG, "WiFi available elapsedMs=${elapsedMs()}")
                    DiagnosticLog.append(
                        context,
                        TAG,
                        "WiFi available elapsedMs=${elapsedMs()} hidden=${configuration.isHidden} hasBssid=${configuration.bssid != null}",
                    )
                    callbackState.onAvailable(net.networkHandle)
                    if (callbackState.isReady(net.networkHandle)) deferred.complete(net)
                }
            }

            override fun onCapabilitiesChanged(net: Network, capabilities: NetworkCapabilities) {
                synchronized(connectionLock) {
                    if (callback !== this || (network != null && network != net)) return
                    val info = capabilities.transportInfo as? WifiInfo
                    val matches = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        CameraVendorWifiJoinEvidencePolicy.matchesNetworkIdentity(
                            configuration.ssid, configuration.bssid, info?.ssid, info?.bssid,
                            deliveredByExactRequest = requestHasExactIdentity,
                        )
                    if (callbackState.onCapabilitiesChanged(net.networkHandle, matches)) deferred.complete(net)
                    if (!matches) {
                        deferred.completeExceptionally(IllegalStateException("WiFi capability identity does not match target"))
                        if (network == net) loseNetwork(cm, net, callbackState)
                    }
                }
            }

            override fun onLinkPropertiesChanged(net: Network, lp: LinkProperties) {
                synchronized(connectionLock) {
                    if (callback !== this || (network != null && network != net)) return
                    val ready = CameraWifiRoutePolicy.routeAddresses(lp).isNotEmpty()
                    callbackState.onLinkPropertiesChanged(net.networkHandle, ready)
                    if (!ready && network == net) loseNetwork(cm, net, callbackState)
                    if (callbackState.isReady(net.networkHandle)) deferred.complete(net)
                }
            }

            override fun onUnavailable() {
                synchronized(connectionLock) {
                    if (callback !== this) return
                    network?.let { loseNetwork(cm, it, callbackState) }
                    callbackState.close()
                    Log.w(TAG, "WiFi unavailable elapsedMs=${elapsedMs()}")
                    DiagnosticLog.append(
                        context,
                        TAG,
                        "WiFi unavailable elapsedMs=${elapsedMs()} hidden=${configuration.isHidden} hasBssid=${configuration.bssid != null}",
                    )
                    deferred.completeExceptionally(Exception("无法连接相机 WiFi"))
                }
            }

            override fun onLost(net: Network) {
                synchronized(connectionLock) {
                    if (callback !== this) return
                    Log.w(TAG, "WiFi lost")
                    val wasCurrent = callbackState.isCurrentNetwork(net.networkHandle)
                    loseNetwork(cm, net, callbackState)
                    if (wasCurrent) {
                        deferred.completeExceptionally(IllegalStateException("Camera WiFi lost before handoff"))
                    }
                }
            }
        }

        runCatching {
            wifiManager?.startScan() == true
        }.onSuccess { started ->
            DiagnosticLog.append(context, TAG, "WiFi active scan requested started=$started")
        }.onFailure { error ->
            DiagnosticLog.append(context, TAG, "WiFi active scan request failed", error)
        }

        synchronized(connectionLock) {
            check(owner === token) { "WiFi request retired" }
            callback = cb
            this.callbackState = callbackState
            exactRequestProvenance = requestHasExactIdentity
            cm.requestNetwork(request, cb)
        }
        Log.d(
            TAG,
            "Requesting WiFi: hidden=${configuration.isHidden} ssidLength=${configuration.ssid.length} " +
                "hasBssid=${configuration.bssid != null}",
        )
        DiagnosticLog.append(
            context,
            TAG,
            "WiFi request started hidden=${configuration.isHidden} hasBssid=${configuration.bssid != null} " +
                "timeoutMs=$timeoutMs",
        )

        return awaitRequestedOrExistingNetwork(
            cm,
            wifiManager,
            configuration,
            deferred,
            cb,
            callbackState,
            timeoutMs,
            ::elapsedMs,
        )
    }

    private fun loseNetwork(cm: ConnectivityManager, net: Network, state: WifiNetworkCallbackState) {
        val event = state.onLost(net.networkHandle)
        if (network != net) return
        network = null
        if (cm.boundNetworkForProcess == net) cm.bindProcessToNetwork(null)
        event?.let(onTransportEvent)
    }

    // Caller holds connectionLock. A request callback may be keeping a newly joined AP alive.
    // Keep that lease until disconnect, but only the observer owns events for a reused Network.
    private fun bindExisting(
        cm: ConnectivityManager,
        wifiManager: WifiManager?,
        configuration: CameraVendorWifiNetworkConfiguration,
    ): Network? {
        val existing = alreadyConnectedCameraWifi(cm, wifiManager, configuration) ?: return null
        if (CameraWifiRoutePolicy.routeAddresses(cm.getLinkProperties(existing)).isEmpty()) return null
        val state = WifiNetworkCallbackState()
        val observer = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(net: Network) {
                synchronized(connectionLock) {
                    if (callback === this && existing == net) loseNetwork(cm, net, state)
                }
            }

            override fun onCapabilitiesChanged(net: Network, capabilities: NetworkCapabilities) {
                if (net != existing) return
                val info = capabilities.transportInfo as? WifiInfo
                if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    !CameraVendorWifiJoinEvidencePolicy.matchesNetworkIdentity(
                        configuration.ssid, configuration.bssid, info?.ssid, info?.bssid,
                        deliveredByExactRequest = false, trustedCurrentNetwork = true,
                    )) onLost(net)
            }

            override fun onLinkPropertiesChanged(net: Network, lp: LinkProperties) {
                if (net == existing && CameraWifiRoutePolicy.routeAddresses(lp).isEmpty()) onLost(net)
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.registerNetworkCallback(request, observer)
        retainedRequest = callback
        callbackState?.close()
        callback = observer
        callbackState = state
        exactRequestProvenance = false
        check(alreadyConnectedCameraWifi(cm, wifiManager, configuration) == existing &&
            CameraWifiRoutePolicy.routeAddresses(cm.getLinkProperties(existing)).isNotEmpty()) {
            "Existing WiFi evidence changed before binding"
        }
        state.onAvailable(existing.networkHandle)
        state.onCapabilitiesChanged(existing.networkHandle, true)
        state.onLinkPropertiesChanged(existing.networkHandle, true)
        check(cm.bindProcessToNetwork(existing)) { "Camera WiFi binding failed" }
        network = existing
        return existing
    }

    private suspend fun awaitRequestedOrExistingNetwork(
        cm: ConnectivityManager,
        wifiManager: WifiManager?,
        configuration: CameraVendorWifiNetworkConfiguration,
        deferred: CompletableDeferred<Network>,
        requestCallback: ConnectivityManager.NetworkCallback,
        callbackState: WifiNetworkCallbackState,
        timeoutMs: Long,
        elapsedMs: () -> Long,
    ): Network = withTimeout(timeoutMs) {
        var lastKnownSsid: String? = null
        var lastKnownBssid: String? = null
        var matchedNetwork: Network? = null
        while (matchedNetwork == null) {
            synchronized(connectionLock) {
                check(callback === requestCallback) { "WiFi request retired" }
                if (!deferred.isCompleted && !callbackState.hasCurrentNetwork()) {
                    matchedNetwork = bindExisting(cm, wifiManager, configuration)
                }
            }

            if (matchedNetwork == null) {
                currentWifiIdentity(wifiManager)?.let { identity ->
                    if (identity.ssid != lastKnownSsid || identity.bssid != lastKnownBssid) {
                        lastKnownSsid = identity.ssid
                        lastKnownBssid = identity.bssid
                        DiagnosticLog.append(
                            context,
                            TAG,
                            "WiFi current network not matched elapsedMs=${elapsedMs()} " +
                                "ssidKnown=${!identity.ssid.isNullOrBlank()} bssidKnown=${!identity.bssid.isNullOrBlank()}",
                        )
                    }
                }

                val networkFromRequest = withTimeoutOrNull(CURRENT_WIFI_POLL_INTERVAL_MS) {
                    deferred.await()
                }
                if (networkFromRequest != null) {
                    synchronized(connectionLock) {
                        check(callback === requestCallback && callbackState.isReady(networkFromRequest.networkHandle)) {
                            "Camera WiFi request lost or retired before binding"
                        }
                        val capabilities = cm.getNetworkCapabilities(networkFromRequest)
                        val info = capabilities?.transportInfo as? WifiInfo
                        check(capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                            CameraVendorWifiJoinEvidencePolicy.matchesNetworkIdentity(
                                configuration.ssid, configuration.bssid, info?.ssid, info?.bssid,
                                deliveredByExactRequest = exactRequestProvenance,
                            ) &&
                            CameraWifiRoutePolicy.routeAddresses(cm.getLinkProperties(networkFromRequest)).isNotEmpty()) { "Camera WiFi evidence changed before binding" }
                        check(cm.bindProcessToNetwork(networkFromRequest)) { "Camera WiFi binding failed" }
                        network = networkFromRequest
                        matchedNetwork = networkFromRequest
                    }
                }
            }
        }
        matchedNetwork
    }

    @SuppressLint("MissingPermission")
    private fun alreadyConnectedCameraWifi(
        cm: ConnectivityManager,
        wifiManager: WifiManager?,
        configuration: CameraVendorWifiNetworkConfiguration,
    ): Network? {
        val wifiNetworks = cm.allNetworks.filter { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        val explicit = wifiNetworks.filter { net ->
            val info = cm.getNetworkCapabilities(net)?.transportInfo as? WifiInfo
            CameraVendorWifiJoinEvidencePolicy.identityMatches(
                configuration.ssid, configuration.bssid, info?.ssid, info?.bssid,
            )
        }
        if (explicit.isNotEmpty()) return explicit.singleOrNull()
        val identity = currentWifiIdentity(wifiManager) ?: return null
        if (!CameraCurrentWifiMatchPolicy.matches(identity.ssid, identity.bssid, configuration)) return null
        val candidate = wifiNetworks.singleOrNull() ?: wifiNetworks.singleOrNull { it == cm.activeNetwork } ?: return null
        val info = cm.getNetworkCapabilities(candidate)?.transportInfo as? WifiInfo
        return candidate.takeIf {
            CameraVendorWifiJoinEvidencePolicy.matchesNetworkIdentity(
                configuration.ssid, configuration.bssid, info?.ssid, info?.bssid,
                deliveredByExactRequest = false, trustedCurrentNetwork = true,
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun currentWifiIdentity(wifiManager: WifiManager?): CurrentWifiIdentity? =
        runCatching {
            val info = wifiManager?.connectionInfo ?: return null
            CurrentWifiIdentity(ssid = info.ssid, bssid = info.bssid)
        }.getOrNull()

    fun disconnect(token: WifiRequestToken? = null) {
        synchronized(connectionLock) {
            if (token != null && token !== owner) return
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val retired = callback
            callbackState?.close()
            callbackState = null
            callback = null
            val lease = retainedRequest
            val previous = network
            retainedRequest = null
            owner = null
            targetIdentity = null
            network = null
            exactRequestProvenance = false
            try {
                if (previous != null && cm.boundNetworkForProcess == previous) cm.bindProcessToNetwork(null)
            } finally {
                try { retired?.let { cm.unregisterNetworkCallback(it) } }
                finally { lease?.let { cm.unregisterNetworkCallback(it) } }
            }
        }
    }

    fun bindTransportSession(identity: CameraSessionIdentity): CameraWifiTransportBinding? =
        synchronized(connectionLock) {
            val target = network ?: return@synchronized null
            val cm = context.getSystemService(ConnectivityManager::class.java)
            if (cm.boundNetworkForProcess != target ||
                CameraWifiRoutePolicy.routeAddresses(cm.getLinkProperties(target)).isEmpty()) return@synchronized null
            callbackState?.bindTransport(identity, target.networkHandle)
        }

    internal fun recordConnectionDiagnostic(message: String, error: Throwable? = null) {
        DiagnosticLog.append(context, TAG, message, error)
    }

    private data class CurrentWifiIdentity(
        val ssid: String?,
        val bssid: String?,
    )

    private companion object {
        const val CURRENT_WIFI_POLL_INTERVAL_MS = 500L
    }
}

sealed interface WifiTransportEvent {
    data class Lost(val binding: CameraWifiTransportBinding) : WifiTransportEvent
}

internal class WifiNetworkCallbackState {
    private var active = true
    private var currentNetworkHandle: Long? = null
    private var transportBinding: CameraWifiTransportBinding? = null
    private val networkHandlesWithCameraRoute = mutableSetOf<Long>()
    private val targetNetworkHandles = mutableSetOf<Long>()

    fun onAvailable(networkHandle: Long): Boolean {
        if (!active) return false
        currentNetworkHandle = networkHandle
        return networkHandle in networkHandlesWithCameraRoute
    }

    fun onLinkPropertiesChanged(networkHandle: Long, hasCameraRoute: Boolean): Boolean {
        if (!active) return false
        if (hasCameraRoute) networkHandlesWithCameraRoute += networkHandle
        else networkHandlesWithCameraRoute -= networkHandle
        return currentNetworkHandle == networkHandle && hasCameraRoute
    }

    fun onLost(networkHandle: Long): WifiTransportEvent? {
        if (!active) return null
        targetNetworkHandles -= networkHandle
        networkHandlesWithCameraRoute -= networkHandle
        if (currentNetworkHandle != networkHandle) return null
        currentNetworkHandle = null
        val binding = transportBinding?.takeIf { it.networkHandle == networkHandle } ?: return null
        transportBinding = null
        return WifiTransportEvent.Lost(binding)
    }

    fun bindTransport(identity: CameraSessionIdentity, networkHandle: Long): CameraWifiTransportBinding? {
        if (!isReady(networkHandle)) return null
        return CameraWifiTransportBinding(identity, networkHandle).also { transportBinding = it }
    }

    fun hasCurrentNetwork(): Boolean = currentNetworkHandle != null

    fun isCurrentNetwork(networkHandle: Long): Boolean = active && currentNetworkHandle == networkHandle

    fun onCapabilitiesChanged(networkHandle: Long, matchesTarget: Boolean): Boolean {
        if (!active) return false
        if (matchesTarget) targetNetworkHandles += networkHandle
        else targetNetworkHandles -= networkHandle
        return isReady(networkHandle)
    }

    fun isReady(networkHandle: Long): Boolean =
        active && currentNetworkHandle == networkHandle &&
            networkHandle in networkHandlesWithCameraRoute && networkHandle in targetNetworkHandles

    fun close() {
        active = false
        transportBinding = null
        currentNetworkHandle = null
        networkHandlesWithCameraRoute.clear()
        targetNetworkHandles.clear()
    }
}

internal object CameraWifiRoutePolicy {
    fun hasCameraRoute(addresses: List<InetAddress>): Boolean =
        addresses.any { it is Inet4Address && it.isSiteLocalAddress }

    fun routeAddresses(properties: LinkProperties?, host: String = CameraVendorConst.DEFAULT_CAMERA_IP): List<String> {
        if (properties == null || !InetAddresses.isNumericAddress(host)) return emptyList()
        val peer = InetAddresses.parseNumericAddress(host) as? Inet4Address ?: return emptyList()
        val routes = properties.routes.filter { it.destination.address is Inet4Address }
        val route = routes.filter { it.matches(peer) }.maxByOrNull { it.destination.prefixLength }
        if (routes.isNotEmpty() && route == null) return emptyList()
        if (Build.VERSION.SDK_INT >= 33 && route != null && route.type != RouteInfo.RTN_UNICAST) return emptyList()
        return properties.linkAddresses.mapNotNull { link ->
            val address = link.address as? Inet4Address ?: return@mapNotNull null
            if (!address.isSiteLocalAddress || address == peer) return@mapNotNull null
            // Without an explicit IPv4 route, only a directly attached peer is eligible.
            if (route == null && !samePrefix(address, peer, link.prefixLength)) return@mapNotNull null
            address.hostAddress
        }
    }

    private fun samePrefix(local: Inet4Address, peer: Inet4Address, prefix: Int): Boolean {
        if (prefix !in 1..32) return false
        val a = local.address
        val b = peer.address
        return (0 until prefix).all { bit ->
            val mask = 128 shr (bit % 8)
            ((a[bit / 8].toInt() xor b[bit / 8].toInt()) and mask) == 0
        }
    }

    fun isReady(addresses: List<InetAddress>, processBound: Boolean): Boolean =
        processBound && hasCameraRoute(addresses)
}

data class WifiConnectionEvidence(
    val ssid: String,
    val bssid: String?,
    val networkHandleDigest: String,
    val routeAddress: String,
    val exactTarget: Boolean,
    val socketBoundToTargetNetwork: Boolean,
)

internal object CameraCurrentWifiMatchPolicy {
    fun matches(
        currentSsid: String?,
        currentBssid: String?,
        configuration: CameraVendorWifiNetworkConfiguration,
    ): Boolean {
        val ssid = normalizedSsid(currentSsid)
        if (ssid == null || ssid != configuration.ssid) return false
        val expectedBssid = configuration.bssid?.lowercase()
        if (expectedBssid != null) {
            return currentBssid?.lowercase() == expectedBssid
        }
        return true
    }

    private fun normalizedSsid(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("<unknown ssid>", ignoreCase = true)) return null
        return trimmed.removeSurrounding("\"").takeIf { it.isNotBlank() }
    }
}

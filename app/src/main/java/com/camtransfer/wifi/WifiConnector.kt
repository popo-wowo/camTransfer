package com.camtransfer.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.LinkProperties
import android.net.MacAddress
import android.os.PatternMatcher
import android.os.SystemClock
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraWifiTransportBinding
import com.camtransfer.service.DiagnosticLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress

private const val TAG = "WifiConnector"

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
    private val connectionLock = Any()

    val connectedNetwork: Network? get() = network

    fun evidenceFor(
        configuration: CameraVendorWifiNetworkConfiguration,
        network: Network = requireNotNull(connectedNetwork) { "camera WiFi is not connected" },
    ): WifiConnectionEvidence {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val identity = currentWifiIdentity(wifiManager)
        val networkInfo = cm.getNetworkCapabilities(network)?.transportInfo as? WifiInfo
        val routeAddress = cm.getLinkProperties(network)
            ?.linkAddresses
            ?.firstOrNull { it.address.isSiteLocalAddress }
            ?.address
            ?.hostAddress
        val networkBound = cm.boundNetworkForProcess == network
        val identityMatches = CameraVendorWifiJoinEvidencePolicy.identityMatches(
            expectedSsid = configuration.ssid,
            expectedBssid = configuration.bssid,
            actualSsid = identity?.ssid,
            actualBssid = identity?.bssid,
        )
        val deliveredByExactRequest = exactRequestProvenance && network == connectedNetwork
        val networkIdentityMatches =
            CameraVendorWifiJoinEvidencePolicy.matchesNetworkIdentity(
                configuration.ssid, configuration.bssid, networkInfo?.ssid, networkInfo?.bssid,
                deliveredByExactRequest,
                trustedCurrentNetwork = identityMatches && network == connectedNetwork,
            )
        val exactTarget = networkIdentityMatches && CameraVendorWifiJoinEvidencePolicy.isExactTargetEvidence(
            expectedSsid = configuration.ssid,
            expectedBssid = configuration.bssid,
            actualSsid = identity?.ssid,
            actualBssid = identity?.bssid,
            routeAddress = routeAddress,
            networkBound = networkBound,
            deliveredByExactRequest = deliveredByExactRequest,
        )
        DiagnosticLog.append(
            context,
            TAG,
            "WiFi evidence exactTarget=$exactTarget identityMatches=$identityMatches networkIdentityMatches=$networkIdentityMatches " +
                "routePresent=${!routeAddress.isNullOrBlank()} networkBound=$networkBound " +
                "requestProvenance=${exactRequestProvenance && network == connectedNetwork}",
        )
        return WifiConnectionEvidence(
            ssid = identity?.ssid?.trim()?.removeSurrounding("\"").orEmpty(),
            bssid = identity?.bssid,
            networkHandleDigest = CameraVendorWifiJoinEvidencePolicy.networkHandleDigest(network.networkHandle),
            routeAddress = routeAddress.orEmpty(),
            exactTarget = exactTarget,
            socketBoundToTargetNetwork = networkBound,
        )
    }

    suspend fun connect(
        configuration: CameraVendorWifiNetworkConfiguration,
        timeoutMs: Long = 30_000,
    ): Network {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

        disconnect()
        alreadyConnectedCameraWifi(cm, wifiManager, configuration)?.let { existing ->
            DiagnosticLog.append(context, TAG, "WiFi already connected before request hasBssid=${configuration.bssid != null}")
            if (CameraWifiRoutePolicy.hasCameraRoute(
                    cm.getLinkProperties(existing)?.linkAddresses.orEmpty().map { it.address },
                )) {
                synchronized(connectionLock) {
                    check(cm.bindProcessToNetwork(existing)) { "Camera WiFi binding failed" }
                    network = existing
                }
                return existing
            }
        }

        var exactBssidApplied = configuration.bssid == null
        val builder = WifiNetworkSpecifier.Builder()
            .setSsidPattern(PatternMatcher(configuration.ssid, PatternMatcher.PATTERN_LITERAL))
            .setWpa2Passphrase(configuration.passphrase)
        if (configuration.isHidden) {
            builder.setIsHiddenSsid(true)
        }
        configuration.bssid?.let { bssid ->
            runCatching {
                builder.setBssid(MacAddress.fromString(bssid))
                exactBssidApplied = true
            }.onFailure { error ->
                DiagnosticLog.append(context, TAG, "WiFi BSSID ignored: invalid format", error)
            }
        }
        val specifier = builder.build()
        exactRequestProvenance = CameraVendorWifiJoinEvidencePolicy.hasExactRequestProvenance(
            exactSsidApplied = true,
            expectedBssid = configuration.bssid,
            exactBssidApplied = exactBssidApplied,
        )
        val requestHasExactIdentity = exactRequestProvenance

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val deferred = CompletableDeferred<Network>()
        val callbackState = WifiNetworkCallbackState()
        this.callbackState = callbackState
        val requestStartMs = SystemClock.elapsedRealtime()

        fun elapsedMs(): Long = SystemClock.elapsedRealtime() - requestStartMs

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(net: Network) {
                synchronized(connectionLock) {
                    if (callback !== this) return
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
                    if (callback !== this) return
                    val info = capabilities.transportInfo as? WifiInfo
                    val matches = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        CameraVendorWifiJoinEvidencePolicy.matchesNetworkIdentity(
                            configuration.ssid, configuration.bssid, info?.ssid, info?.bssid,
                            deliveredByExactRequest = requestHasExactIdentity,
                        )
                    if (callbackState.onCapabilitiesChanged(net.networkHandle, matches)) deferred.complete(net)
                    if (!matches) {
                        deferred.completeExceptionally(IllegalStateException("WiFi capability identity does not match target"))
                        if (network == net) {
                            network = null
                            cm.bindProcessToNetwork(null)
                            callbackState.onLost(net.networkHandle)?.let(onTransportEvent)
                        }
                    }
                }
            }

            override fun onLinkPropertiesChanged(net: Network, lp: LinkProperties) {
                synchronized(connectionLock) {
                    if (callback !== this) return
                    callbackState.onLinkPropertiesChanged(
                        networkHandle = net.networkHandle,
                        hasCameraRoute = CameraWifiRoutePolicy.hasCameraRoute(
                            lp.linkAddresses.map { it.address },
                        ),
                    )
                    if (callbackState.isReady(net.networkHandle)) deferred.complete(net)
                }
            }

            override fun onUnavailable() {
                synchronized(connectionLock) {
                    if (callback !== this) return
                    callbackState.close()
                    Log.w(TAG, "WiFi unavailable elapsedMs=${elapsedMs()}")
                    DiagnosticLog.append(
                        context,
                        TAG,
                        "WiFi unavailable elapsedMs=${elapsedMs()} hidden=${configuration.isHidden} hasBssid=${configuration.bssid != null}",
                    )
                    deferred.completeExceptionally(Exception("无法连接相机 WiFi: ${configuration.ssid}"))
                }
            }

            override fun onLost(net: Network) {
                synchronized(connectionLock) {
                    if (callback !== this) return
                    Log.w(TAG, "WiFi lost")
                    val wasCurrent = callbackState.isCurrentNetwork(net.networkHandle)
                    val event = callbackState.onLost(net.networkHandle)
                    if (wasCurrent) {
                        deferred.completeExceptionally(IllegalStateException("Camera WiFi lost before handoff"))
                    }
                    if (event != null && network == net) {
                        network = null
                        cm.bindProcessToNetwork(null)
                        onTransportEvent(event)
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

        return try {
            synchronized(connectionLock) {
                callback = cb
                cm.requestNetwork(request, cb)
            }
            Log.d(
                TAG,
                "Requesting WiFi: hidden=${configuration.isHidden} ssidLength=${configuration.ssid.length} " +
                    "hasBssid=${configuration.bssid != null} passphraseLength=${configuration.passphrase.length}",
            )
            DiagnosticLog.append(
                context,
                TAG,
                "WiFi request started hidden=${configuration.isHidden} hasBssid=${configuration.bssid != null} " +
                    "timeoutMs=$timeoutMs passphraseLength=${configuration.passphrase.length}",
            )

            awaitRequestedOrExistingNetwork(
                cm,
                wifiManager,
                configuration,
                deferred,
                cb,
                callbackState,
                timeoutMs,
                ::elapsedMs,
            )
        } catch (error: Throwable) {
            synchronized(connectionLock) {
                callbackState.close()
                if (callback === cb) {
                    try { disconnect() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                }
            }
            throw error
        }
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
            alreadyConnectedCameraWifi(cm, wifiManager, configuration)?.let { existing ->
                DiagnosticLog.append(
                    context,
                    TAG,
                    "WiFi current network matched elapsedMs=${elapsedMs()} hasBssid=${configuration.bssid != null}",
                )
                synchronized(connectionLock) {
                    check(callback === requestCallback) { "WiFi request retired" }
                    if (CameraWifiRoutePolicy.hasCameraRoute(
                            cm.getLinkProperties(existing)?.linkAddresses.orEmpty().map { it.address },
                        )) {
                        check(cm.bindProcessToNetwork(existing)) { "Camera WiFi binding failed" }
                        network = existing
                        exactRequestProvenance = false
                        matchedNetwork = existing
                    }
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
                            CameraWifiRoutePolicy.hasCameraRoute(
                                cm.getLinkProperties(networkFromRequest)?.linkAddresses.orEmpty().map { it.address },
                            )) { "Camera WiFi evidence changed before binding" }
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
        val identity = currentWifiIdentity(wifiManager) ?: return null
        if (!CameraCurrentWifiMatchPolicy.matches(identity.ssid, identity.bssid, configuration)) return null
        val wifiNetworks = cm.allNetworks.filter { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        return wifiNetworks.firstOrNull { net ->
            val info = cm.getNetworkCapabilities(net)?.transportInfo as? WifiInfo
            info != null && CameraVendorWifiJoinEvidencePolicy.matchesNetworkIdentity(
                configuration.ssid, configuration.bssid, info.ssid, info.bssid,
                deliveredByExactRequest = false,
                trustedCurrentNetwork = net == cm.activeNetwork || wifiNetworks.size == 1,
            )
        } ?: wifiNetworks.filter { net ->
            val info = cm.getNetworkCapabilities(net)?.transportInfo as? WifiInfo
            (info?.ssid.isNullOrBlank() || info?.ssid.equals("<unknown ssid>", ignoreCase = true)) &&
                CameraVendorWifiJoinEvidencePolicy.matchesNetworkIdentity(
                    configuration.ssid, configuration.bssid, info?.ssid, info?.bssid,
                    deliveredByExactRequest = false, trustedCurrentNetwork = true,
                )
        }.let { unknown -> unknown.firstOrNull { it == cm.activeNetwork } ?: unknown.singleOrNull() }
    }

    @SuppressLint("MissingPermission")
    private fun currentWifiIdentity(wifiManager: WifiManager?): CurrentWifiIdentity? =
        runCatching {
            val info = wifiManager?.connectionInfo ?: return null
            CurrentWifiIdentity(ssid = info.ssid, bssid = info.bssid)
        }.getOrNull()

    fun disconnect() {
        synchronized(connectionLock) {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val retired = callback
            callbackState?.close()
            callbackState = null
            callback = null
            cm.bindProcessToNetwork(null)
            network = null
            exactRequestProvenance = false
            retired?.let { cm.unregisterNetworkCallback(it) }
        }
    }

    fun bindTransportSession(identity: CameraSessionIdentity): CameraWifiTransportBinding? =
        synchronized(connectionLock) {
            val handle = network?.networkHandle ?: return@synchronized null
            callbackState?.bindTransport(identity, handle)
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
        addresses.any(InetAddress::isSiteLocalAddress)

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

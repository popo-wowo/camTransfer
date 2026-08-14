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
import android.net.wifi.WifiManager
import android.util.Log
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraWifiTransportBinding
import com.camtransfer.service.DiagnosticLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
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

    val connectedNetwork: Network? get() = network

    fun evidenceFor(
        configuration: CameraVendorWifiNetworkConfiguration,
        network: Network = requireNotNull(connectedNetwork) { "camera WiFi is not connected" },
    ): WifiConnectionEvidence {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val identity = currentWifiIdentity(wifiManager)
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
        val exactTarget = CameraVendorWifiJoinEvidencePolicy.isExactTargetEvidence(
            expectedSsid = configuration.ssid,
            expectedBssid = configuration.bssid,
            actualSsid = identity?.ssid,
            actualBssid = identity?.bssid,
            routeAddress = routeAddress,
            networkBound = networkBound,
            deliveredByExactRequest = exactRequestProvenance && network == connectedNetwork,
        )
        DiagnosticLog.append(
            context,
            TAG,
            "WiFi evidence exactTarget=$exactTarget identityMatches=$identityMatches " +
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
            cm.bindProcessToNetwork(existing)
            require(
                CameraWifiRoutePolicy.isReady(
                    addresses = cm.getLinkProperties(existing)?.linkAddresses.orEmpty().map { it.address },
                    processBound = cm.boundNetworkForProcess == existing,
                ),
            ) { "camera WiFi existing network is not route-ready and process-bound" }
            network = existing
            return existing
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

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val deferred = CompletableDeferred<Network>()
        val linkPropertiesReady = CompletableDeferred<Unit>()
        val callbackState = WifiNetworkCallbackState()
        this.callbackState = callbackState
        val requestStartMs = SystemClock.elapsedRealtime()

        fun elapsedMs(): Long = SystemClock.elapsedRealtime() - requestStartMs

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(net: Network) {
                Log.d(TAG, "WiFi available elapsedMs=${elapsedMs()}")
                DiagnosticLog.append(
                    context,
                    TAG,
                    "WiFi available elapsedMs=${elapsedMs()} hidden=${configuration.isHidden} hasBssid=${configuration.bssid != null}",
                )
                cm.bindProcessToNetwork(net)
                network = net
                if (callbackState.onAvailable(net.networkHandle)) {
                    linkPropertiesReady.complete(Unit)
                }
                deferred.complete(net)
            }

            override fun onLinkPropertiesChanged(net: Network, lp: LinkProperties) {
                if (callbackState.onLinkPropertiesChanged(
                        networkHandle = net.networkHandle,
                        hasCameraRoute = CameraWifiRoutePolicy.hasCameraRoute(
                            lp.linkAddresses.map { it.address },
                        ),
                    )
                ) {
                    linkPropertiesReady.complete(Unit)
                }
            }

            override fun onUnavailable() {
                Log.w(TAG, "WiFi unavailable elapsedMs=${elapsedMs()}")
                DiagnosticLog.append(
                    context,
                    TAG,
                    "WiFi unavailable elapsedMs=${elapsedMs()} hidden=${configuration.isHidden} hasBssid=${configuration.bssid != null}",
                )
                deferred.completeExceptionally(Exception("无法连接相机 WiFi: ${configuration.ssid}"))
            }

            override fun onLost(net: Network) {
                Log.w(TAG, "WiFi lost")
                val event = callbackState.onLost(net.networkHandle)
                if (event != null && network == net) {
                    network = null
                    cm.bindProcessToNetwork(null)
                    onTransportEvent(event)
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

        callback = cb
        cm.requestNetwork(request, cb)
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

        return try {
            awaitRequestedOrExistingNetwork(
                cm,
                wifiManager,
                configuration,
                deferred,
                linkPropertiesReady,
                timeoutMs,
                ::elapsedMs,
            )
        } catch (error: TimeoutCancellationException) {
            DiagnosticLog.append(
                context,
                TAG,
                "WiFi request timed out elapsedMs=${elapsedMs()} hidden=${configuration.isHidden} " +
                    "hasBssid=${configuration.bssid != null} timeoutMs=$timeoutMs",
            )
            disconnect()
            throw error
        }
    }

    private suspend fun awaitRequestedOrExistingNetwork(
        cm: ConnectivityManager,
        wifiManager: WifiManager?,
        configuration: CameraVendorWifiNetworkConfiguration,
        deferred: CompletableDeferred<Network>,
        linkPropertiesReady: CompletableDeferred<Unit>,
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
                cm.bindProcessToNetwork(existing)
                network = existing
                require(
                    CameraWifiRoutePolicy.isReady(
                        addresses = cm.getLinkProperties(existing)?.linkAddresses.orEmpty().map { it.address },
                        processBound = cm.boundNetworkForProcess == existing,
                    ),
                ) { "camera WiFi has no local route" }
                matchedNetwork = existing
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
                    matchedNetwork = networkFromRequest
                    linkPropertiesReady.await()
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
        return cm.allNetworks.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: cm.activeNetwork
    }

    @SuppressLint("MissingPermission")
    private fun currentWifiIdentity(wifiManager: WifiManager?): CurrentWifiIdentity? =
        runCatching {
            val info = wifiManager?.connectionInfo ?: return null
            CurrentWifiIdentity(ssid = info.ssid, bssid = info.bssid)
        }.getOrNull()

    fun disconnect() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        callback?.let {
            cm.unregisterNetworkCallback(it)
            callback = null
        }
        cm.bindProcessToNetwork(null)
        network = null
        callbackState = null
        exactRequestProvenance = false
    }

    fun bindTransportSession(identity: CameraSessionIdentity): CameraWifiTransportBinding? {
        val handle = network?.networkHandle ?: return null
        return callbackState?.bindTransport(identity, handle)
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
    private var currentNetworkHandle: Long? = null
    private var transportBinding: CameraWifiTransportBinding? = null
    private val networkHandlesWithCameraRoute = mutableSetOf<Long>()

    fun onAvailable(networkHandle: Long): Boolean {
        currentNetworkHandle = networkHandle
        return networkHandle in networkHandlesWithCameraRoute
    }

    fun onLinkPropertiesChanged(networkHandle: Long, hasCameraRoute: Boolean): Boolean {
        if (hasCameraRoute) networkHandlesWithCameraRoute += networkHandle
        else networkHandlesWithCameraRoute -= networkHandle
        return currentNetworkHandle == networkHandle && hasCameraRoute
    }

    fun onLost(networkHandle: Long): WifiTransportEvent? {
        networkHandlesWithCameraRoute -= networkHandle
        if (currentNetworkHandle != networkHandle) return null
        currentNetworkHandle = null
        val binding = transportBinding?.takeIf { it.networkHandle == networkHandle } ?: return null
        transportBinding = null
        return WifiTransportEvent.Lost(binding)
    }

    fun bindTransport(
        identity: CameraSessionIdentity,
        networkHandle: Long,
    ): CameraWifiTransportBinding? {
        if (currentNetworkHandle != networkHandle) return null
        return CameraWifiTransportBinding(identity, networkHandle).also { transportBinding = it }
    }

    fun hasCurrentNetwork(): Boolean = currentNetworkHandle != null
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
        if (ssid == null || !ssid.equals(configuration.ssid, ignoreCase = true)) return false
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

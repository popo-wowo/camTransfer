package com.camtransfer.runtime.connection

import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.runtime.CameraSessionIdentity

class FujifilmConnectionAttempt(
    val expectedIdentity: CameraSessionIdentity,
    val facts: CameraCompatibilityFacts,
    val plan: CameraConnectionPlan,
) {
    private val acquiredResources = mutableListOf<FujifilmConnectionResource>()

    fun acquired(resource: FujifilmConnectionResource) {
        acquiredResources += resource
    }

    internal fun resources(): List<FujifilmConnectionResource> = acquiredResources.toList()
}

interface FujifilmConnectionResource {
    val resourceID: String
}

data class DiscoveredEndpoint(val evidence: CameraConnectionEvidence.DiscoveryCompleted)
data class ResolvedCamera(val evidence: CameraConnectionEvidence.IdentityResolved)

data class BleSession(
    val evidence: CameraConnectionEvidence.PairedOrReconnected,
    private val resource: FujifilmConnectionResource,
) : FujifilmConnectionResource by resource

data class TransferAuthorization(val evidence: CameraConnectionEvidence.TransferAuthorized)
data class CameraAccessPoint(val evidence: CameraConnectionEvidence.CameraAccessPointReady)

data class WifiBinding(
    val evidence: CameraConnectionEvidence.WifiBound,
    private val resource: FujifilmConnectionResource,
) : FujifilmConnectionResource by resource

data class PtpTransport(
    val evidence: CameraConnectionEvidence.PtpTransportConnected,
    private val resource: FujifilmConnectionResource,
) : FujifilmConnectionResource by resource

data class InitializedPtp(val evidence: CameraConnectionEvidence.PtpInitAcknowledged)

data class OpenCameraSession(
    val evidence: CameraConnectionEvidence.PtpSessionOpened,
    private val resource: FujifilmConnectionResource,
) : FujifilmConnectionResource by resource

data class NegotiatedGalleryFunction(val evidence: CameraConnectionEvidence.FunctionNegotiated)

class FujifilmEngineAttemptException(
    message: String,
    cause: Throwable? = null,
    partialResources: List<FujifilmConnectionResource> = emptyList(),
) : RuntimeException(message, cause) {
    val partialResources: List<FujifilmConnectionResource> = partialResources.toList()
}

class FujifilmPreparedGallerySession internal constructor(
    val evidence: CameraConnectionEvidence.GallerySessionPrepared,
    val identity: CameraSessionIdentity,
    val capabilities: CameraMediaCapabilities,
    internal val operations: CameraTransportOperations,
    resource: FujifilmConnectionResource?,
) {
    val resource: FujifilmConnectionResource = requireNotNull(resource) {
        "prepared gallery session must own a cleanup resource"
    }
}

interface FujifilmProtocolEngine {
    suspend fun discover(attempt: FujifilmConnectionAttempt): DiscoveredEndpoint
    suspend fun resolveIdentity(discovered: DiscoveredEndpoint, attempt: FujifilmConnectionAttempt): ResolvedCamera
    suspend fun reconnectOrPair(camera: ResolvedCamera, attempt: FujifilmConnectionAttempt): BleSession
    suspend fun authorizeTransfer(ble: BleSession, attempt: FujifilmConnectionAttempt): TransferAuthorization
    suspend fun activateWirelessGallery(authorization: TransferAuthorization, attempt: FujifilmConnectionAttempt): CameraAccessPoint
    suspend fun joinCameraWifi(accessPoint: CameraAccessPoint, attempt: FujifilmConnectionAttempt): WifiBinding
    suspend fun openPtpTransport(wifi: WifiBinding, attempt: FujifilmConnectionAttempt): PtpTransport
    suspend fun initializePtp(transport: PtpTransport, attempt: FujifilmConnectionAttempt): InitializedPtp
    suspend fun openCameraSession(initialized: InitializedPtp, attempt: FujifilmConnectionAttempt): OpenCameraSession
    suspend fun inspectGalleryFunction(session: OpenCameraSession, attempt: FujifilmConnectionAttempt): NegotiatedGalleryFunction
    suspend fun prepareGallerySession(function: NegotiatedGalleryFunction, attempt: FujifilmConnectionAttempt): FujifilmPreparedGallerySession
    suspend fun cleanup(resources: List<FujifilmConnectionResource>, reason: String)
}

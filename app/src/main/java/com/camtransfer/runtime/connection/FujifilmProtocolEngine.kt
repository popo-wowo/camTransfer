package com.camtransfer.runtime.connection

import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.runtime.CameraSessionIdentity

data class FujifilmConnectionAttempt(
    val expectedIdentity: CameraSessionIdentity,
    val facts: CameraCompatibilityFacts,
    val plan: CameraConnectionPlan,
)

interface FujifilmConnectionResource {
    val resourceID: String
}

data class FujifilmEngineStep<E : CameraConnectionEvidence>(
    val evidence: E,
    val resource: FujifilmConnectionResource? = null,
)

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
    suspend fun discover(attempt: FujifilmConnectionAttempt): FujifilmEngineStep<CameraConnectionEvidence.DiscoveryCompleted>
    suspend fun resolveIdentity(attempt: FujifilmConnectionAttempt): FujifilmEngineStep<CameraConnectionEvidence.IdentityResolved>
    suspend fun reconnectOrPair(attempt: FujifilmConnectionAttempt): FujifilmEngineStep<CameraConnectionEvidence.PairedOrReconnected>
    suspend fun authorizeTransfer(attempt: FujifilmConnectionAttempt): FujifilmEngineStep<CameraConnectionEvidence.TransferAuthorized>
    suspend fun activateWirelessGallery(attempt: FujifilmConnectionAttempt): FujifilmEngineStep<CameraConnectionEvidence.CameraAccessPointReady>
    suspend fun joinCameraWifi(attempt: FujifilmConnectionAttempt): FujifilmEngineStep<CameraConnectionEvidence.WifiBound>
    suspend fun openPtpTransport(attempt: FujifilmConnectionAttempt): FujifilmEngineStep<CameraConnectionEvidence.PtpTransportConnected>
    suspend fun initializePtp(attempt: FujifilmConnectionAttempt): FujifilmEngineStep<CameraConnectionEvidence.PtpInitAcknowledged>
    suspend fun openCameraSession(attempt: FujifilmConnectionAttempt): FujifilmEngineStep<CameraConnectionEvidence.PtpSessionOpened>
    suspend fun inspectGalleryFunction(attempt: FujifilmConnectionAttempt): FujifilmEngineStep<CameraConnectionEvidence.FunctionNegotiated>
    suspend fun prepareGallerySession(attempt: FujifilmConnectionAttempt): FujifilmPreparedGallerySession
    suspend fun cleanup(resources: List<FujifilmConnectionResource>, reason: String)
}

package com.camtransfer.runtime.connection

import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.runtime.CameraSessionIdentity
import java.util.UUID

data class FujifilmAttemptFence(
    val connectionSessionID: UUID,
    val generation: Long,
    val planRevision: Int,
)

enum class FujifilmInputFenceFailureKind {
    FOREIGN_SESSION,
    STALE_GENERATION,
}

class FujifilmInputFenceException(
    val kind: FujifilmInputFenceFailureKind,
    message: String,
) : IllegalArgumentException(message)

internal fun FujifilmAttemptFence.requireInputFor(expectedIdentity: CameraSessionIdentity) {
    if (connectionSessionID != expectedIdentity.sessionID) {
        throw FujifilmInputFenceException(
            FujifilmInputFenceFailureKind.FOREIGN_SESSION,
            "input handle belongs to another session",
        )
    }
    if (generation != expectedIdentity.generation) {
        throw FujifilmInputFenceException(
            FujifilmInputFenceFailureKind.STALE_GENERATION,
            "input handle generation is stale",
        )
    }
}

interface FujifilmAttemptBound {
    val fence: FujifilmAttemptFence
}

class FujifilmConnectionAttempt(
    val expectedIdentity: CameraSessionIdentity,
    val facts: CameraCompatibilityFacts,
    val plan: CameraConnectionPlan,
) {
    fun fence() = FujifilmAttemptFence(expectedIdentity.sessionID, expectedIdentity.generation, plan.revision)

    private val acquiredResources = mutableListOf<FujifilmConnectionResource>()

    fun acquired(resource: FujifilmConnectionResource) {
        require(resource.resourceID.isNotBlank()) { "connection resource ID must not be blank" }
        synchronized(acquiredResources) { acquiredResources += resource }
    }

    internal fun resources(): List<FujifilmConnectionResource> =
        synchronized(acquiredResources) { acquiredResources.toList() }
}

interface FujifilmConnectionResource {
    val resourceID: String
}

data class DiscoveredEndpoint(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.DiscoveryCompleted,
) : FujifilmAttemptBound
data class ResolvedCamera(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.IdentityResolved,
) : FujifilmAttemptBound

data class BleSession(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.PairedOrReconnected,
    private val resource: FujifilmConnectionResource,
) : FujifilmConnectionResource by resource, FujifilmAttemptBound

data class TransferAuthorization(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.TransferAuthorized,
) : FujifilmAttemptBound
data class CameraAccessPoint(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.CameraAccessPointReady,
) : FujifilmAttemptBound

data class WifiBinding(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.WifiBound,
    private val resource: FujifilmConnectionResource,
) : FujifilmConnectionResource by resource, FujifilmAttemptBound

data class PtpTransport(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.PtpTransportConnected,
    private val resource: FujifilmConnectionResource,
) : FujifilmConnectionResource by resource, FujifilmAttemptBound

data class InitializedPtp(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.PtpInitAcknowledged,
) : FujifilmAttemptBound

data class OpenCameraSession(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.PtpSessionOpened,
    private val resource: FujifilmConnectionResource,
) : FujifilmConnectionResource by resource, FujifilmAttemptBound

data class NegotiatedGalleryFunction(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.FunctionNegotiated,
) : FujifilmAttemptBound

class FujifilmEngineAttemptException(
    message: String,
    cause: Throwable? = null,
    partialResources: List<FujifilmConnectionResource> = emptyList(),
) : RuntimeException(message, cause) {
    val partialResources: List<FujifilmConnectionResource> = partialResources.toList()
}

class FujifilmPreparedGallerySession internal constructor(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.GallerySessionPrepared,
    val identity: CameraSessionIdentity,
    val capabilities: CameraMediaCapabilities,
    internal val operations: CameraTransportOperations,
    resource: FujifilmConnectionResource?,
) : FujifilmAttemptBound {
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

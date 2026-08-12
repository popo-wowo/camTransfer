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

interface FujifilmBackendHandle

private object EmptyFujifilmBackendHandle : FujifilmBackendHandle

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
    internal val engineHandle: FujifilmBackendHandle = EmptyFujifilmBackendHandle,
) : FujifilmAttemptBound
data class ResolvedCamera(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.IdentityResolved,
    internal val engineHandle: FujifilmBackendHandle = EmptyFujifilmBackendHandle,
) : FujifilmAttemptBound

data class BleSession(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.PairedOrReconnected,
    private val resource: FujifilmConnectionResource,
    internal val engineHandle: FujifilmBackendHandle = EmptyFujifilmBackendHandle,
) : FujifilmConnectionResource by resource, FujifilmAttemptBound

data class TransferAuthorization(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.TransferAuthorized,
    internal val engineHandle: FujifilmBackendHandle = EmptyFujifilmBackendHandle,
) : FujifilmAttemptBound
data class CameraAccessPoint(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.CameraAccessPointReady,
    internal val engineHandle: FujifilmBackendHandle = EmptyFujifilmBackendHandle,
) : FujifilmAttemptBound

data class WifiBinding(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.WifiBound,
    private val resource: FujifilmConnectionResource,
    internal val engineHandle: FujifilmBackendHandle = EmptyFujifilmBackendHandle,
) : FujifilmConnectionResource by resource, FujifilmAttemptBound

data class PtpTransport(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.PtpTransportConnected,
    private val resource: FujifilmConnectionResource,
    internal val engineHandle: FujifilmBackendHandle = EmptyFujifilmBackendHandle,
) : FujifilmConnectionResource by resource, FujifilmAttemptBound

data class InitializedPtp(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.PtpInitAcknowledged,
    internal val engineHandle: FujifilmBackendHandle = EmptyFujifilmBackendHandle,
) : FujifilmAttemptBound

data class OpenCameraSession(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.PtpSessionOpened,
    private val resource: FujifilmConnectionResource,
    internal val engineHandle: FujifilmBackendHandle = EmptyFujifilmBackendHandle,
) : FujifilmConnectionResource by resource, FujifilmAttemptBound

data class NegotiatedGalleryFunction(
    override val fence: FujifilmAttemptFence,
    val evidence: CameraConnectionEvidence.FunctionNegotiated,
    internal val engineHandle: FujifilmBackendHandle = EmptyFujifilmBackendHandle,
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

internal data class FujifilmDiscoveredEndpointResult(
    val endpointCount: Int,
    val handle: FujifilmBackendHandle,
)

internal data class FujifilmResolvedCameraResult(
    val cameraID: String,
    val endpointDigest: String,
    val compatibilityFamily: CameraCompatibilityFamilyEvidence,
    val handle: FujifilmBackendHandle,
)

internal data class FujifilmBleSessionResult(
    val gattIdentity: String,
    val targetRecordIdentity: String,
    val persistence: CameraPairingPersistenceEvidence,
    val discoveredServices: Set<UUID>,
    val discoveredCharacteristics: Set<UUID>,
    val handle: FujifilmBackendHandle,
    val resource: FujifilmConnectionResource,
)

internal data class FujifilmTransferAuthorizationResult(
    val credentialSource: String,
    val credentialReferenceDigest: String,
    val handle: FujifilmBackendHandle,
)

internal data class FujifilmCameraAccessPointResult(
    val activationAcknowledged: Boolean,
    val transferState: CameraAccessPointTransferState,
    val handle: FujifilmBackendHandle,
)

internal data class FujifilmWifiBindingResult(
    val ssid: String,
    val bssidDigest: String?,
    val networkHandleDigest: String,
    val routeAddress: String,
    val routeMatchesCamera: Boolean,
    val socketBoundToTargetNetwork: Boolean,
    val handle: FujifilmBackendHandle,
    val resource: FujifilmConnectionResource,
)

internal data class FujifilmPtpTransportResult(
    val host: String,
    val port: Int,
    val networkHandleDigest: String,
    val socketBoundToTargetNetwork: Boolean,
    val handle: FujifilmBackendHandle,
    val resource: FujifilmConnectionResource,
)

internal data class FujifilmInitializedPtpResult(
    val strategy: PtpInitStrategyID,
    val transport: CameraPtpTransport,
    val handle: FujifilmBackendHandle,
)

internal data class FujifilmOpenCameraSessionResult(
    val sessionID: String,
    val handle: FujifilmBackendHandle,
    val resource: FujifilmConnectionResource,
)

internal data class FujifilmNegotiatedGalleryFunctionResult(
    val outcome: CameraNegotiationOutcome,
    val handle: FujifilmBackendHandle,
)

internal data class FujifilmPreparedGallerySessionResult(
    val identity: CameraSessionIdentity,
    val capabilities: CameraMediaCapabilities,
    val operations: CameraTransportOperations,
    val resource: FujifilmConnectionResource,
)

/**
 * Wire-facing one-attempt backend. Implementations return facts observed from the operation they
 * just performed; retry, timeout and cross-strategy fallback remain Orchestrator responsibilities.
 */
internal interface FujifilmProtocolEngineBackend {
    suspend fun discover(attempt: FujifilmConnectionAttempt): FujifilmDiscoveredEndpointResult
    suspend fun resolveIdentity(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt): FujifilmResolvedCameraResult
    suspend fun reconnectOrPair(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt): FujifilmBleSessionResult
    suspend fun authorizeTransfer(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt): FujifilmTransferAuthorizationResult
    suspend fun activateWirelessGallery(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt): FujifilmCameraAccessPointResult
    suspend fun joinCameraWifi(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt): FujifilmWifiBindingResult
    suspend fun openPtpTransport(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt): FujifilmPtpTransportResult
    suspend fun initializePtp(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt): FujifilmInitializedPtpResult
    suspend fun openCameraSession(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt): FujifilmOpenCameraSessionResult
    suspend fun inspectGalleryFunction(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt): FujifilmNegotiatedGalleryFunctionResult
    suspend fun prepareGallerySession(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt): FujifilmPreparedGallerySessionResult
    suspend fun cleanup(resources: List<FujifilmConnectionResource>, reason: String)
}

internal typealias FujifilmPrimitiveAcquired = (FujifilmConnectionResource) -> Unit

internal data class FujifilmProtocolPrimitivePorts(
    val discover: suspend (FujifilmConnectionAttempt, FujifilmPrimitiveAcquired) -> FujifilmDiscoveredEndpointResult,
    val resolveIdentity: suspend (FujifilmBackendHandle, FujifilmConnectionAttempt, FujifilmPrimitiveAcquired) -> FujifilmResolvedCameraResult,
    val reconnectOrPair: suspend (FujifilmBackendHandle, FujifilmConnectionAttempt, FujifilmPrimitiveAcquired) -> FujifilmBleSessionResult,
    val authorizeTransfer: suspend (FujifilmBackendHandle, FujifilmConnectionAttempt, FujifilmPrimitiveAcquired) -> FujifilmTransferAuthorizationResult,
    val activateWirelessGallery: suspend (FujifilmBackendHandle, FujifilmConnectionAttempt, FujifilmPrimitiveAcquired) -> FujifilmCameraAccessPointResult,
    val joinCameraWifi: suspend (FujifilmBackendHandle, FujifilmConnectionAttempt, FujifilmPrimitiveAcquired) -> FujifilmWifiBindingResult,
    val openPtpTransport: suspend (FujifilmBackendHandle, FujifilmConnectionAttempt, FujifilmPrimitiveAcquired) -> FujifilmPtpTransportResult,
    val initializePtp: suspend (FujifilmBackendHandle, FujifilmConnectionAttempt, FujifilmPrimitiveAcquired) -> FujifilmInitializedPtpResult,
    val openCameraSession: suspend (FujifilmBackendHandle, FujifilmConnectionAttempt, FujifilmPrimitiveAcquired) -> FujifilmOpenCameraSessionResult,
    val inspectGalleryFunction: suspend (FujifilmBackendHandle, FujifilmConnectionAttempt, FujifilmPrimitiveAcquired) -> FujifilmNegotiatedGalleryFunctionResult,
    val prepareGallerySession: suspend (FujifilmBackendHandle, FujifilmConnectionAttempt, FujifilmPrimitiveAcquired) -> FujifilmPreparedGallerySessionResult,
    val cleanup: suspend (List<FujifilmConnectionResource>, String) -> Unit,
)

/**
 * Concrete production backend that wires the typed Engine contract to injected Android/wire
 * primitives. Task 5 installs the live scanner, GATT, Network and PTP owners into these ports.
 * Every method invokes exactly one primitive; loops, timeout and retry are deliberately absent.
 */
internal class PrimitiveFujifilmProtocolEngineBackend(
    private val ports: FujifilmProtocolPrimitivePorts,
) : FujifilmProtocolEngineBackend {
    override suspend fun discover(attempt: FujifilmConnectionAttempt): FujifilmDiscoveredEndpointResult =
        ports.discover(attempt, attempt::acquired)

    override suspend fun resolveIdentity(
        handle: FujifilmBackendHandle,
        attempt: FujifilmConnectionAttempt,
    ): FujifilmResolvedCameraResult = ports.resolveIdentity(handle, attempt, attempt::acquired)

    override suspend fun reconnectOrPair(
        handle: FujifilmBackendHandle,
        attempt: FujifilmConnectionAttempt,
    ): FujifilmBleSessionResult = ports.reconnectOrPair(handle, attempt, attempt::acquired)

    override suspend fun authorizeTransfer(
        handle: FujifilmBackendHandle,
        attempt: FujifilmConnectionAttempt,
    ): FujifilmTransferAuthorizationResult = ports.authorizeTransfer(handle, attempt, attempt::acquired)

    override suspend fun activateWirelessGallery(
        handle: FujifilmBackendHandle,
        attempt: FujifilmConnectionAttempt,
    ): FujifilmCameraAccessPointResult = ports.activateWirelessGallery(handle, attempt, attempt::acquired)

    override suspend fun joinCameraWifi(
        handle: FujifilmBackendHandle,
        attempt: FujifilmConnectionAttempt,
    ): FujifilmWifiBindingResult = ports.joinCameraWifi(handle, attempt, attempt::acquired)

    override suspend fun openPtpTransport(
        handle: FujifilmBackendHandle,
        attempt: FujifilmConnectionAttempt,
    ): FujifilmPtpTransportResult = ports.openPtpTransport(handle, attempt, attempt::acquired)

    override suspend fun initializePtp(
        handle: FujifilmBackendHandle,
        attempt: FujifilmConnectionAttempt,
    ): FujifilmInitializedPtpResult = ports.initializePtp(handle, attempt, attempt::acquired)

    override suspend fun openCameraSession(
        handle: FujifilmBackendHandle,
        attempt: FujifilmConnectionAttempt,
    ): FujifilmOpenCameraSessionResult = ports.openCameraSession(handle, attempt, attempt::acquired)

    override suspend fun inspectGalleryFunction(
        handle: FujifilmBackendHandle,
        attempt: FujifilmConnectionAttempt,
    ): FujifilmNegotiatedGalleryFunctionResult = ports.inspectGalleryFunction(handle, attempt, attempt::acquired)

    override suspend fun prepareGallerySession(
        handle: FujifilmBackendHandle,
        attempt: FujifilmConnectionAttempt,
    ): FujifilmPreparedGallerySessionResult = ports.prepareGallerySession(handle, attempt, attempt::acquired)

    override suspend fun cleanup(resources: List<FujifilmConnectionResource>, reason: String) =
        ports.cleanup(resources, reason)
}

internal class DefaultFujifilmProtocolEngine(
    private val backend: FujifilmProtocolEngineBackend,
) : FujifilmProtocolEngine {
    override suspend fun discover(attempt: FujifilmConnectionAttempt): DiscoveredEndpoint {
        val result = backend.discover(attempt)
        return DiscoveredEndpoint(
            attempt.fence(),
            CameraConnectionEvidence.DiscoveryCompleted(revision(attempt), rule(attempt), result.endpointCount),
            result.handle,
        )
    }

    override suspend fun resolveIdentity(
        discovered: DiscoveredEndpoint,
        attempt: FujifilmConnectionAttempt,
    ): ResolvedCamera = from(discovered, attempt) {
        val result = backend.resolveIdentity(discovered.engineHandle, attempt)
        ResolvedCamera(
            attempt.fence(),
            CameraConnectionEvidence.IdentityResolved(
                revision(attempt), rule(attempt), result.cameraID,
                CameraBleEndpointEvidence(result.endpointDigest), result.compatibilityFamily,
            ),
            result.handle,
        )
    }

    override suspend fun reconnectOrPair(camera: ResolvedCamera, attempt: FujifilmConnectionAttempt): BleSession =
        from(camera, attempt) {
            val result = backend.reconnectOrPair(camera.engineHandle, attempt)
            attempt.acquired(result.resource)
            BleSession(
                attempt.fence(),
                CameraConnectionEvidence.PairedOrReconnected(
                    revision(attempt), rule(attempt), result.gattIdentity, result.targetRecordIdentity,
                    result.persistence, result.discoveredServices, result.discoveredCharacteristics,
                ),
                result.resource,
                result.handle,
            )
        }

    override suspend fun authorizeTransfer(
        ble: BleSession,
        attempt: FujifilmConnectionAttempt,
    ): TransferAuthorization = from(ble, attempt) {
        val result = backend.authorizeTransfer(ble.engineHandle, attempt)
        TransferAuthorization(
            attempt.fence(),
            CameraConnectionEvidence.TransferAuthorized(
                revision(attempt), rule(attempt),
                CameraTransferAuthorizationEvidence.CredentialReference(
                    result.credentialSource,
                    result.credentialReferenceDigest,
                ),
            ),
            result.handle,
        )
    }

    override suspend fun activateWirelessGallery(
        authorization: TransferAuthorization,
        attempt: FujifilmConnectionAttempt,
    ): CameraAccessPoint = from(authorization, attempt) {
        val result = backend.activateWirelessGallery(authorization.engineHandle, attempt)
        CameraAccessPoint(
            attempt.fence(),
            CameraConnectionEvidence.CameraAccessPointReady(
                revision(attempt), rule(attempt), result.activationAcknowledged, result.transferState,
            ),
            result.handle,
        )
    }

    override suspend fun joinCameraWifi(
        accessPoint: CameraAccessPoint,
        attempt: FujifilmConnectionAttempt,
    ): WifiBinding = from(accessPoint, attempt) {
        val result = backend.joinCameraWifi(accessPoint.engineHandle, attempt)
        attempt.acquired(result.resource)
        WifiBinding(
            attempt.fence(),
            CameraConnectionEvidence.WifiBound(
                revision(attempt), rule(attempt), result.ssid, result.bssidDigest,
                CameraTargetNetworkEvidence(result.networkHandleDigest, result.socketBoundToTargetNetwork),
                result.routeAddress, result.routeMatchesCamera,
            ),
            result.resource,
            result.handle,
        )
    }

    override suspend fun openPtpTransport(
        wifi: WifiBinding,
        attempt: FujifilmConnectionAttempt,
    ): PtpTransport = from(wifi, attempt) {
        val result = backend.openPtpTransport(wifi.engineHandle, attempt)
        attempt.acquired(result.resource)
        PtpTransport(
            attempt.fence(),
            CameraConnectionEvidence.PtpTransportConnected(
                revision(attempt), rule(attempt), result.host, result.port,
                CameraTargetNetworkEvidence(result.networkHandleDigest, result.socketBoundToTargetNetwork),
            ),
            result.resource,
            result.handle,
        )
    }

    override suspend fun initializePtp(
        transport: PtpTransport,
        attempt: FujifilmConnectionAttempt,
    ): InitializedPtp = from(transport, attempt) {
        val result = backend.initializePtp(transport.engineHandle, attempt)
        InitializedPtp(
            attempt.fence(),
            CameraConnectionEvidence.PtpInitAcknowledged(
                revision(attempt), rule(attempt), result.strategy, result.transport,
            ),
            result.handle,
        )
    }

    override suspend fun openCameraSession(
        initialized: InitializedPtp,
        attempt: FujifilmConnectionAttempt,
    ): OpenCameraSession = from(initialized, attempt) {
        val result = backend.openCameraSession(initialized.engineHandle, attempt)
        attempt.acquired(result.resource)
        OpenCameraSession(
            attempt.fence(),
            CameraConnectionEvidence.PtpSessionOpened(revision(attempt), rule(attempt), result.sessionID),
            result.resource,
            result.handle,
        )
    }

    override suspend fun inspectGalleryFunction(
        session: OpenCameraSession,
        attempt: FujifilmConnectionAttempt,
    ): NegotiatedGalleryFunction = from(session, attempt) {
        val result = backend.inspectGalleryFunction(session.engineHandle, attempt)
        NegotiatedGalleryFunction(
            attempt.fence(),
            CameraConnectionEvidence.FunctionNegotiated(
                revision(attempt), rule(attempt), attempt.plan.negotiationStrategy, result.outcome,
            ),
            result.handle,
        )
    }

    override suspend fun prepareGallerySession(
        function: NegotiatedGalleryFunction,
        attempt: FujifilmConnectionAttempt,
    ): FujifilmPreparedGallerySession = from(function, attempt) {
        val result = backend.prepareGallerySession(function.engineHandle, attempt)
        attempt.acquired(result.resource)
        FujifilmPreparedGallerySession(
            fence = attempt.fence(),
            evidence = CameraConnectionEvidence.GallerySessionPrepared(
                revision(attempt), rule(attempt), attempt.plan.galleryBootstrapStrategy,
            ),
            identity = result.identity,
            capabilities = result.capabilities,
            operations = result.operations,
            resource = result.resource,
        )
    }

    override suspend fun cleanup(resources: List<FujifilmConnectionResource>, reason: String) =
        backend.cleanup(resources, reason)

    private suspend fun <T> from(
        input: FujifilmAttemptBound,
        attempt: FujifilmConnectionAttempt,
        block: suspend () -> T,
    ): T {
        input.fence.requireInputFor(attempt.expectedIdentity)
        return block()
    }

    private fun revision(attempt: FujifilmConnectionAttempt) = attempt.plan.revision
    private fun rule(attempt: FujifilmConnectionAttempt) =
        requireNotNull(attempt.plan.matchedRuleId) { "production engine requires a matched compatibility rule" }
}

package com.camtransfer.runtime.connection

import android.annotation.SuppressLint
import android.bluetooth.le.ScanResult
import android.bluetooth.BluetoothDevice
import android.net.Network
import com.camtransfer.ble.CameraAccessPointReadyTimeout
import com.camtransfer.ble.CameraVendorAdvertisement
import com.camtransfer.ble.CameraVendorBleProfile
import com.camtransfer.ble.CameraVendorBleHandshake
import com.camtransfer.ble.CameraVendorBleHandshakeMode
import com.camtransfer.ble.CameraVendorBleScanner
import com.camtransfer.ble.CameraVendorBleReconnectPolicy
import com.camtransfer.ble.CameraVendorBleTransferActivationPolicy
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.protocol.CameraVendorConst
import com.camtransfer.protocol.CameraVendorPtpConnectionStartupPolicy
import com.camtransfer.protocol.CameraVendorPtpInitPolicy
import com.camtransfer.protocol.CameraVendorPtpInitVariant
import com.camtransfer.protocol.CameraVendorFunctionInspection
import com.camtransfer.protocol.PtpConnection
import com.camtransfer.protocol.PtpTransportOpenResult
import com.camtransfer.protocol.PtpInitRejectedException
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationIDs
import com.camtransfer.runtime.telemetry.CameraRuntimeDiagnosticCode
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvidence
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeOwner
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.emitSafely
import com.camtransfer.service.CameraVendorCameraIdentityPolicy
import com.camtransfer.service.CameraVendorPairedCameraRecord
import com.camtransfer.wifi.CameraVendorWifiJoinPolicy
import com.camtransfer.wifi.CameraVendorWifiNetworkConfiguration
import com.camtransfer.wifi.WifiConnector
import com.camtransfer.wifi.WifiConnectionEvidence
import com.camtransfer.wifi.WifiRequestToken
import java.util.UUID
import java.net.SocketTimeoutException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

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
    val ptpInitStrategy: PtpInitStrategyID = plan.ptpInitStrategy,
    val bleEndpointStrategy: BleEndpointStrategyID = plan.bleEndpointStrategies.firstOrNull()
        ?: error("connection plan has no BLE endpoint strategy"),
) {
    fun fence() = FujifilmAttemptFence(expectedIdentity.sessionID, expectedIdentity.generation, plan.revision)

    private val acquiredResources = mutableListOf<FujifilmConnectionResource>()

    fun acquired(resource: FujifilmConnectionResource) {
        require(resource.resourceID.isNotBlank()) { "connection resource ID must not be blank" }
        synchronized(acquiredResources) {
            if (acquiredResources.none { it.resourceID == resource.resourceID }) {
                acquiredResources += resource
            }
        }
    }

    internal fun resources(): List<FujifilmConnectionResource> =
        synchronized(acquiredResources) { acquiredResources.toList() }
}

interface FujifilmConnectionResource {
    val resourceID: String
    val physicalOwnerID: String get() = resourceID
}

internal interface FujifilmClosableConnectionResource : FujifilmConnectionResource {
    suspend fun close(reason: String)
}

internal fun List<FujifilmConnectionResource>.distinctPhysicalResourcesForCleanup(): List<FujifilmConnectionResource> =
    distinctBy { it.physicalOwnerID }

internal object FujifilmProductionResourceCleanup {
    suspend fun cleanup(resources: List<FujifilmConnectionResource>, reason: String) {
        var firstFailure: Throwable? = null
        resources.distinctPhysicalResourcesForCleanup().forEach { resource ->
            val result = runCatching {
                val closable = resource as? FujifilmClosableConnectionResource
                    ?: error("production resource is not closable: ${resource.resourceID}")
                closable.close(reason)
            }
            result.exceptionOrNull()?.let { failure ->
                if (firstFailure == null) firstFailure = failure else firstFailure?.addSuppressed(failure)
            }
        }
        firstFailure?.let { throw it }
    }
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

open class FujifilmEngineAttemptException(
    message: String,
    cause: Throwable? = null,
    partialResources: List<FujifilmConnectionResource> = emptyList(),
) : RuntimeException(message, cause) {
    val partialResources: List<FujifilmConnectionResource> = partialResources.toList()
}

class FujifilmPtpInitWireException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class FujifilmBleEndpointAttemptException(
    val strategy: BleEndpointStrategyID,
    message: String,
    cause: Throwable? = null,
    partialResources: List<FujifilmConnectionResource> = emptyList(),
) : FujifilmEngineAttemptException(message, cause, partialResources)

internal object FujifilmPtpInitWireBoundary {
    suspend fun <T> run(strategy: PtpInitStrategyID, operation: suspend () -> T): T = try {
        operation()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (rejected: PtpInitRejectedException) {
        throw FujifilmPtpInitWireException("PTP INIT ${strategy.value} rejected", rejected)
    } catch (timeout: SocketTimeoutException) {
        throw FujifilmPtpInitWireException("PTP INIT ${strategy.value} timed out", timeout)
    }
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
    val identityKind: CameraResolvedIdentityKind = CameraResolvedIdentityKind.CANONICAL,
)

internal data class FujifilmBleAdvertisement(
    val deviceName: String?,
    val bluetoothAddress: String,
    val redSerialSuffix: String? = null,
    val red: Boolean = false,
    val connectedRedService: Boolean = false,
)

internal object FujifilmBleAdvertisementNameResolver {
    fun resolve(deviceName: () -> String?, scanRecordName: String?): String? =
        runCatching { deviceName() }.getOrNull() ?: scanRecordName
}

@SuppressLint("MissingPermission")
private fun scanDeviceName(scan: ScanResult): String? =
    FujifilmBleAdvertisementNameResolver.resolve(
        deviceName = { scan.device.name },
        scanRecordName = scan.scanRecord?.deviceName,
    )

internal object FujifilmTargetPairingRecordMatcher {
    fun matches(
        record: CameraVendorPairedCameraRecord,
        advertisement: FujifilmBleAdvertisement,
    ): Boolean {
        val expectedAddress = record.bluetoothAddress.normalizedBluetoothAddress()
        if (expectedAddress.isBlank() || expectedAddress != advertisement.bluetoothAddress.normalizedBluetoothAddress()) return false
        if (!advertisement.red) return true
        if (!advertisement.connectedRedService) return false
        val suffix = advertisement.redSerialSuffix ?: return true
        return (record.serialNumber.isBlank() || record.serialNumber.endsWith(suffix)) &&
            (record.deviceName.isBlank() || advertisement.deviceName == null || record.deviceName == advertisement.deviceName)
    }

    fun requireUnique(
        record: CameraVendorPairedCameraRecord,
        matches: List<FujifilmBleAdvertisement>,
    ): FujifilmBleAdvertisement? = matches.singleOrNull()

    private fun String?.normalizedBluetoothAddress(): String = this?.trim()?.uppercase().orEmpty()
}

internal object FujifilmOfficialScanCandidateSelector {
    fun select(
        record: CameraVendorPairedCameraRecord,
        advertisements: List<FujifilmBleAdvertisement>,
    ): FujifilmBleAdvertisement {
        if (record.bluetoothAddress.isNullOrBlank()) {
            throw FujifilmBleEndpointAttemptException(
                BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN,
                "official reconnect scan requires a stored Bluetooth address",
            )
        }
        val matches = advertisements.filter { FujifilmTargetPairingRecordMatcher.matches(record, it) }
        return FujifilmTargetPairingRecordMatcher.requireUnique(record, matches)
            ?: throw FujifilmBleEndpointAttemptException(
                BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN,
                "official reconnect scan requires exactly one target advertisement; matches=${matches.size}",
            )
    }
}

internal data class FujifilmOfficialScanObservation<T>(
    val advertisement: FujifilmBleAdvertisement,
    val value: T,
)

internal object FujifilmOfficialScanCandidateCollector {
    suspend fun <T> select(
        record: CameraVendorPairedCameraRecord,
        observations: Flow<FujifilmOfficialScanObservation<T>>,
    ): T {
        if (record.bluetoothAddress.isNullOrBlank()) {
            throw FujifilmBleEndpointAttemptException(
                BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN,
                "official reconnect scan requires a stored Bluetooth address",
            )
        }
        return try {
            withTimeout(productionBleEndpointTimeoutMillis(BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN)) {
                observations.first {
                    FujifilmTargetPairingRecordMatcher.matches(record, it.advertisement)
                }.value
            }
        } catch (timeout: TimeoutCancellationException) {
            throw FujifilmBleEndpointAttemptException(
                BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN,
                "official reconnect scan timed out",
                timeout,
            )
        }
    }
}

internal data class FujifilmBleSessionResult(
    val gattIdentity: String,
    val targetRecordIdentity: String,
    val persistence: CameraPairingPersistenceEvidence,
    val discoveredServices: Set<UUID>,
    val discoveredCharacteristics: Set<UUID>,
    val handle: FujifilmBackendHandle,
    val resource: FujifilmConnectionResource,
    val advertisedServices: Set<UUID> = emptySet(),
    val compatibilityFamily: CameraCompatibilityFamily? = null,
    val modelName: String? = null,
    val firmwareVersion: String? = null,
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
    val resource: FujifilmClosableConnectionResource,
)

internal class FujifilmProtocolStrategyException(
    val strategyKind: String,
    val strategyID: String,
    cause: Throwable? = null,
) : IllegalArgumentException("unsupported $strategyKind strategy: $strategyID", cause)

internal enum class FujifilmActivationPrimitive {
    LEGACY_IMAGE_TRANSFER,
    MODERN_IMAGE_TRANSFER,
}

internal data class FujifilmActivationDispatch(
    val strategy: ActivationStrategyID,
    val primitive: FujifilmActivationPrimitive,
)

internal object FujifilmBleStrategyDispatcher {
    suspend fun pairing(strategy: PairingStrategyID, pair: suspend () -> Unit) {
        when (strategy) {
            PairingStrategyID.VERIFIED_IMAGE_TRANSFER -> pair()
            else -> throw FujifilmProtocolStrategyException("pairing", strategy.value)
        }
    }

    fun selectActivation(strategy: ActivationStrategyID): FujifilmActivationDispatch =
        when (strategy) {
            ActivationStrategyID.LEGACY_IMAGE_TRANSFER ->
                FujifilmActivationDispatch(strategy, FujifilmActivationPrimitive.LEGACY_IMAGE_TRANSFER)
            ActivationStrategyID.MODERN_IMAGE_TRANSFER ->
                FujifilmActivationDispatch(strategy, FujifilmActivationPrimitive.MODERN_IMAGE_TRANSFER)
            else -> throw FujifilmProtocolStrategyException("activation", strategy.value)
        }

    suspend fun activation(
        strategy: ActivationStrategyID,
        activate: suspend (FujifilmActivationDispatch) -> Unit,
    ) {
        activate(selectActivation(strategy))
    }
}

internal object FujifilmProductionEndpointDispatcher {
    suspend fun <T : FujifilmBackendHandle> discover(
        strategy: BleEndpointStrategyID,
        record: CameraVendorPairedCameraRecord,
        directAddress: suspend (String) -> T,
        officialScan: suspend () -> T,
    ): T = when (strategy) {
        BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS -> try {
            directAddress(
                requireNotNull(record.bluetoothAddress?.takeIf { it.isNotBlank() }) {
                    "remembered direct-address attempt requires a stored Bluetooth address"
                },
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            throw FujifilmBleEndpointAttemptException(
                strategy,
                failure.message ?: "direct Bluetooth endpoint resolution failed",
                failure,
            )
        }
        BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN -> officialScan()
    }
}

internal fun productionBleEndpointTimeoutMillis(strategy: BleEndpointStrategyID): Long = when (strategy) {
    BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS -> CameraVendorBleReconnectPolicy.REMEMBERED_DIRECT_CONNECT_TIMEOUT_MS
    BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN -> CameraVendorBleReconnectPolicy.REMEMBERED_RECONNECT_SCAN_TIMEOUT_MS
}

internal const val PRODUCTION_BLE_GATT_HANDSHAKE_BUDGET_MS = 30_000L
internal const val PRODUCTION_BLE_ROUTE_MARGIN_MS = 2_000L

internal fun productionBleEndpointRouteTimeoutMillis(strategy: BleEndpointStrategyID): Long =
    productionBleEndpointTimeoutMillis(strategy) + PRODUCTION_BLE_GATT_HANDSHAKE_BUDGET_MS +
        PRODUCTION_BLE_ROUTE_MARGIN_MS

internal object FujifilmProductionActivation {
    suspend fun execute(
        preferCompressedDownloads: Boolean,
        write: suspend (Boolean) -> Unit,
        awaitReady: suspend () -> Unit,
    ) {
        try {
            write(preferCompressedDownloads)
            awaitReady()
        } catch (timeout: CameraAccessPointReadyTimeout) {
            throw timeout
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw CameraConnectionException(
                CameraConnectionFailure(
                    CameraConnectionFailureKind.BLE_CONNECTION_FAILED,
                    CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY,
                    "BLE activation failed before the access point was ready",
                ),
                failure,
            )
        }
    }
}

internal object FujifilmProductionWifiHandoff {
    suspend fun execute(
        disconnectBle: () -> Unit,
        delay: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        connectWifi: suspend (Long) -> Unit,
    ) {
        disconnectBle()
        delay(CameraVendorBleTransferActivationPolicy.BLUETOOTH_RELEASE_DELAY_MS)
        connectWifi(CameraVendorWifiJoinPolicy.AUTO_JOIN_TIMEOUT_MS)
    }
}

internal object FujifilmPtpInitStrategyDispatcher {
    fun sequence(strategy: PtpInitStrategyID): List<Pair<String, CameraVendorPtpInitVariant>> = try {
        CameraVendorPtpInitPolicy.sequenceForStrategy(strategy.value)
    } catch (failure: IllegalArgumentException) {
        throw FujifilmProtocolStrategyException("PTP INIT sequence", strategy.value, failure)
    }

    suspend fun initialize(
        sequence: PtpInitStrategyID,
        variant: PtpInitStrategyID,
        reopenTransport: suspend () -> Unit,
        initialize: suspend (PtpInitStrategyID) -> Unit,
    ) {
        val variants = sequence(sequence).map { PtpInitStrategyID(it.first) }
        val index = variants.indexOf(variant)
        if (index < 0) throw FujifilmProtocolStrategyException("PTP INIT", variant.value)
        if (index > 0) reopenTransport()
        initialize(variant)
    }
}

internal data class FujifilmGalleryInspectionDispatch(
    val outcome: CameraNegotiationOutcome,
    val inspection: CameraVendorFunctionInspection?,
)

internal object FujifilmGalleryStrategyDispatcher {
    suspend fun inspect(
        strategy: SessionNegotiationStrategyID,
        inspect: suspend () -> CameraVendorFunctionInspection,
    ): FujifilmGalleryInspectionDispatch = when (strategy) {
        SessionNegotiationStrategyID.NOT_REQUIRED_CURRENT_BASELINE -> FujifilmGalleryInspectionDispatch(
            outcome = CameraNegotiationOutcome.NotRequired("current baseline defers function inspection to gallery bootstrap"),
            inspection = null,
        )
        SessionNegotiationStrategyID.CAMERA_VENDOR_OFFICIAL_GALLERY -> {
            val inspection = inspect()
            FujifilmGalleryInspectionDispatch(
                outcome = CameraNegotiationOutcome.Required(inspection.toFunctionEvidence()),
                inspection = inspection,
            )
        }
        else -> throw FujifilmProtocolStrategyException("session negotiation", strategy.value)
    }

    suspend fun bootstrap(
        strategy: GalleryBootstrapStrategyID,
        inspection: CameraVendorFunctionInspection?,
        inspect: suspend () -> CameraVendorFunctionInspection,
        bootstrap: suspend (CameraVendorFunctionInspection) -> Unit,
    ) {
        when (strategy) {
            GalleryBootstrapStrategyID.CURRENT_BASELINE -> bootstrap(inspection ?: inspect())
            GalleryBootstrapStrategyID.NOT_REQUIRED_CURRENT_BASELINE -> Unit
            else -> throw FujifilmProtocolStrategyException("gallery bootstrap", strategy.value)
        }
    }

    private fun CameraVendorFunctionInspection.toFunctionEvidence() = CameraFunctionEvidence(
        functionMode = functionMode,
        cameraFunctionVersion = cameraFunctionVersion,
        selectedFunctionVersion = selectedFunctionVersion,
    )
}

internal enum class FujifilmInitialCatalogPrimitive {
    VENDOR_SPECIFIED_HANDLES,
}

internal data class FujifilmInitialCatalogDispatch(
    val strategy: InitialCatalogStrategyID,
    val primitive: FujifilmInitialCatalogPrimitive,
)

internal object FujifilmInitialCatalogStrategyDispatcher {
    fun select(strategy: InitialCatalogStrategyID): FujifilmInitialCatalogDispatch = when (strategy) {
        InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES,
        InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES_CLIENT_IP_INIT,
        InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES_ZERO_IP_INIT,
        -> FujifilmInitialCatalogDispatch(strategy, FujifilmInitialCatalogPrimitive.VENDOR_SPECIFIED_HANDLES)
        else -> throw FujifilmProtocolStrategyException("initial catalog", strategy.value)
    }

    suspend fun <T> query(
        strategy: InitialCatalogStrategyID,
        queryVendorSpecifiedHandles: suspend (FujifilmInitialCatalogDispatch) -> T,
    ): T = queryVendorSpecifiedHandles(select(strategy))
}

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

internal class FujifilmProductionProtocolPrimitiveFactory(
    private val scanner: CameraVendorBleScanner,
    private val handshake: CameraVendorBleHandshake,
    private val canReuseHandshake: () -> Boolean,
    private val wifiConnector: WifiConnector,
    private val ptpConnection: PtpConnection,
    private val pairingRecordEvidence: (String) -> CameraPairingPersistenceEvidence,
    private val mediaSession: (
        CameraSessionIdentity,
        PtpConnection,
        InitialCatalogStrategyID,
        FujifilmPrimitiveAcquired,
    ) -> FujifilmPreparedGallerySessionResult,
    private val ptpClientName: () -> String,
    private val targetPairingRecord: (String) -> CameraVendorPairedCameraRecord?,
    private val directBluetoothDevice: (String) -> BluetoothDevice,
    private val preferCompressedDownloads: () -> Boolean,
) {
    fun backend(): PrimitiveFujifilmProtocolEngineBackend =
        PrimitiveFujifilmProtocolEngineBackend(ports())

    private fun ports(): FujifilmProtocolPrimitivePorts = FujifilmProtocolPrimitivePorts(
        discover = { attempt, _ ->
            val record = requireNotNull(targetPairingRecord(attempt.expectedIdentity.cameraID)) {
                "no paired camera record for expected identity"
            }
            val handle = FujifilmProductionEndpointDispatcher.discover(
                strategy = attempt.bleEndpointStrategy,
                record = record,
                directAddress = { address -> DirectDeviceHandle(directBluetoothDevice(address), record) },
                officialScan = {
                    val result = FujifilmOfficialScanCandidateCollector.select(
                        record,
                        scanner.scanAll().map { scan ->
                            val red = CameraVendorBleScanner.advertisement(scan) as? CameraVendorAdvertisement.Red
                            FujifilmOfficialScanObservation(
                                FujifilmBleAdvertisement(
                                    deviceName = scanDeviceName(scan),
                                    bluetoothAddress = scan.device.address,
                                    red = red != null,
                                    redSerialSuffix = red?.serialSuffix,
                                    connectedRedService = scan.scanRecord?.serviceUuids.orEmpty().any {
                                        it.uuid == CameraVendorBleProfile.MODERN_PAIR_SERVICE
                                    },
                                ),
                                scan,
                            )
                        },
                    )
                    DiscoveredScanHandle(result, record)
                },
            )
            FujifilmDiscoveredEndpointResult(1, handle)
        },
        resolveIdentity = { handle, attempt, _ ->
            val address = when (handle) {
                is DirectDeviceHandle -> handle.device.address
                is DiscoveredScanHandle -> handle.result.device.address
                else -> error("unsupported BLE endpoint handle")
            }
            FujifilmResolvedCameraResult(
                cameraID = attempt.expectedIdentity.cameraID,
                endpointDigest = endpointDigest(address),
                compatibilityFamily = CameraCompatibilityFamilyEvidence.ExplicitUnknown(
                    "compatibility family awaits GATT evidence",
                ),
                handle = ResolvedEndpointHandle(handle, attempt.expectedIdentity.cameraID),
                identityKind = CameraResolvedIdentityKind.PROVISIONAL_FROM_PAIRING_RECORD,
            )
        },
        reconnectOrPair = { handle, attempt, acquired ->
            val resolved = handle as ResolvedEndpointHandle
            val resource = BleHandshakeResource(handshake, attempt.fence())
            acquired(resource)
            try {
                val reuseHandshake = canReuseHandshake()
                handshake.recordRememberedConnectionAttempt(
                    sessionID = attempt.expectedIdentity.sessionID,
                    generation = attempt.expectedIdentity.generation,
                    authorization = attempt.facts.pairingAuthorization,
                    reuseHandshake = reuseHandshake,
                )
                FujifilmBleStrategyDispatcher.pairing(attempt.plan.pairingStrategy) {
                    if (!reuseHandshake) {
                        when (val endpoint = resolved.endpoint) {
                            is DirectDeviceHandle -> handshake.performHandshake(
                                endpoint.device,
                                autoConnect = true,
                                mode = CameraVendorBleHandshakeMode.forRememberedGallery(
                                    attempt.facts.pairingAuthorization,
                                ),
                            )
                            is DiscoveredScanHandle -> handshake.performHandshake(
                                endpoint.result,
                                mode = CameraVendorBleHandshakeMode.forRememberedGallery(
                                    attempt.facts.pairingAuthorization,
                                ),
                            )
                            else -> error("unsupported BLE endpoint handle")
                        }
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                throw FujifilmBleEndpointAttemptException(
                    attempt.bleEndpointStrategy,
                    failure.message ?: "BLE endpoint handshake failed",
                    failure,
                    listOf(resource),
                )
            }
            val gatt = handshake.currentGattFacts()
            val observedID = CameraVendorCameraIdentityPolicy.cameraId(
                serialNumber = handshake.cameraSerial(),
                deviceName = handshake.cameraName(),
                bluetoothAddress = handshake.bluetoothAddress(),
                wifiSsid = handshake.referenceAppWifiConfigurations().firstOrNull()?.ssid,
            )
            val record = requireNotNull(targetPairingRecord(attempt.expectedIdentity.cameraID))
            if (!CameraVendorCameraIdentityPolicy.matches(
                    record, observedID, handshake.cameraSerial(), handshake.cameraName(), handshake.bluetoothAddress(),
                )
            ) {
                throw CameraConnectionException(CameraConnectionFailure(
                    CameraConnectionFailureKind.IDENTITY_MISMATCH,
                    CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
                    "GATT identity differs from the selected pairing",
                ))
            }
            // Keep the persisted key for pre-migration records once the endpoint is verified.
            val cameraID = record.cameraId
            FujifilmBleSessionResult(
                gattIdentity = cameraID,
                targetRecordIdentity = attempt.expectedIdentity.cameraID,
                persistence = pairingRecordEvidence(cameraID),
                discoveredServices = gatt.services,
                discoveredCharacteristics = gatt.characteristics,
                handle = BleHandshakeHandle(handshake),
                resource = resource,
                advertisedServices = gatt.advertisedServices,
                compatibilityFamily = gatt.compatibilityFamily,
                modelName = gatt.modelName,
                firmwareVersion = gatt.firmwareVersion,
            )
        },
        authorizeTransfer = { handle, _, _ ->
            val active = (handle as BleHandshakeHandle).handshake
            val configuration = requireNotNull(active.refreshReferenceAppWifiConfiguration()) {
                "BLE transfer authorization did not provide a WiFi configuration"
            }
            val digest = requireNotNull(active.transferCredentialReferenceDigest()) {
                "BLE transfer authorization did not provide a credential reference"
            }
            FujifilmTransferAuthorizationResult(
                credentialSource = "ble-gatt",
                credentialReferenceDigest = digest,
                handle = AuthorizedWifiHandle(active, configuration),
            )
        },
        activateWirelessGallery = { handle, attempt, _ ->
            val authorized = handle as AuthorizedWifiHandle
            FujifilmBleStrategyDispatcher.activation(attempt.plan.activationStrategy) { dispatch ->
                when (dispatch.primitive) {
                    FujifilmActivationPrimitive.LEGACY_IMAGE_TRANSFER,
                    FujifilmActivationPrimitive.MODERN_IMAGE_TRANSFER ->
                        FujifilmProductionActivation.execute(
                            preferCompressedDownloads = preferCompressedDownloads(),
                            write = authorized.handshake::writeTransferActivationRequest,
                            awaitReady = authorized.handshake::waitForTransferWifiReady,
                        )
                }
            }
            FujifilmCameraAccessPointResult(
                activationAcknowledged = true,
                transferState = CameraAccessPointTransferState.READY_TO_JOIN_WIFI,
                handle = AccessPointHandle(authorized.handshake, authorized.configuration),
            )
        },
        joinCameraWifi = { handle, attempt, acquired ->
            val accessPoint = handle as AccessPointHandle
            val resource = WifiNetworkResource(wifiConnector, attempt.fence())
            acquired(resource)
            lateinit var network: Network
            FujifilmProductionWifiHandoff.execute(
                disconnectBle = accessPoint.handshake::disconnectForWifiHandoff,
                connectWifi = { timeout -> network = wifiConnector.connect(accessPoint.configuration, timeout, resource.token) },
            )
            val evidence = wifiConnector.evidenceFor(accessPoint.configuration, network, token = resource.token)
            require(evidence.exactTarget) { "WiFi Network evidence does not match the target camera" }
            FujifilmWifiBindingResult(
                ssid = evidence.ssid,
                bssidDigest = evidence.bssid?.let(::endpointDigest),
                networkHandleDigest = evidence.networkHandleDigest,
                routeAddress = evidence.routeAddress,
                routeMatchesCamera = evidence.exactTarget,
                socketBoundToTargetNetwork = evidence.socketBoundToTargetNetwork,
                handle = WifiNetworkHandle(network, accessPoint.configuration, resource.token),
                resource = resource,
            )
        },
        openPtpTransport = { handle, attempt, acquired ->
            val wifi = handle as WifiNetworkHandle
            val resource = PtpTransportResource(ptpConnection, attempt.fence())
            acquired(resource)
            suspend fun openVerifiedSocket(): Pair<PtpTransportOpenResult, WifiConnectionEvidence> {
                val opened = ptpConnection.openTransportOnce(
                    host = CameraVendorConst.DEFAULT_CAMERA_IP,
                    socketFactory = wifi.network.socketFactory,
                    connectTimeoutMs = CameraVendorPtpConnectionStartupPolicy.OPEN_ATTEMPT_TIMEOUT_MS.toInt(),
                    initReadTimeoutMs = CameraVendorPtpConnectionStartupPolicy.INIT_ACK_READ_TIMEOUT_MS.toInt(),
                )
                val socketEvidence = wifiConnector.evidenceFor(
                    wifi.configuration, wifi.network, opened.socketLocalIp, opened.host, wifi.token,
                )
                require(socketEvidence.socketBoundToTargetNetwork) { "PTP socket has no verified camera WiFi route" }
                wifiConnector.recordConnectionDiagnostic("PTP socket route verified")
                return opened to socketEvidence
            }
            wifiConnector.recordConnectionDiagnostic("PTP transport open started")
            val (opened, socketEvidence) = try {
                openVerifiedSocket()
            } catch (failure: Throwable) {
                wifiConnector.recordConnectionDiagnostic("PTP transport open failed", failure)
                throw failure
            }
            FujifilmPtpTransportResult(
                host = opened.host,
                port = opened.port,
                networkHandleDigest = socketEvidence.networkHandleDigest,
                socketBoundToTargetNetwork = socketEvidence.socketBoundToTargetNetwork,
                handle = PtpConnectionHandle(ptpConnection) {
                    ptpConnection.reopenTransportForInitRetry()
                    openVerifiedSocket()
                },
                resource = resource,
            )
        },
        initializePtp = { handle, attempt, acquired ->
            val transport = handle as PtpConnectionHandle
            val connection = transport.connection
            FujifilmPtpInitStrategyDispatcher.initialize(
                sequence = attempt.plan.ptpInitStrategy,
                variant = attempt.ptpInitStrategy,
                reopenTransport = transport.reopenForInitRetry,
            ) { strategy ->
                FujifilmPtpInitWireBoundary.run(strategy) {
                    connection.initializePtpOnce(
                        variant = CameraVendorPtpInitPolicy.variantForStrategy(strategy.value),
                        clientName = ptpClientName(),
                        commandReadTimeoutMs = CameraVendorPtpConnectionStartupPolicy.COMMAND_READ_TIMEOUT_MS.toInt(),
                    )
                }
            }
            FujifilmInitializedPtpResult(
                strategy = attempt.ptpInitStrategy,
                transport = CameraPtpTransport.CAMERA_VENDOR_LEGACY,
                handle = PtpConnectionHandle(connection),
            )
        },
        openCameraSession = { handle, attempt, acquired ->
            val connection = (handle as PtpConnectionHandle).connection
            val resource = PtpSessionResource(connection, attempt.fence())
            acquired(resource)
            val response = connection.openSessionOnce()
            FujifilmOpenCameraSessionResult(
                sessionID = response.sessionNumber.toUInt().toString(),
                handle = OpenPtpSessionHandle(connection),
                resource = resource,
            )
        },
        inspectGalleryFunction = { handle, attempt, _ ->
            val session = handle as OpenPtpSessionHandle
            val dispatch = FujifilmGalleryStrategyDispatcher.inspect(
                strategy = attempt.plan.negotiationStrategy,
                inspect = session.connection::inspectCameraVendorGalleryFunctionOnce,
            )
            FujifilmNegotiatedGalleryFunctionResult(
                outcome = dispatch.outcome,
                handle = InspectedPtpSessionHandle(session.connection, dispatch.inspection),
            )
        },
        prepareGallerySession = { handle, attempt, acquired ->
            val inspected = handle as InspectedPtpSessionHandle
            FujifilmGalleryStrategyDispatcher.bootstrap(
                strategy = attempt.plan.galleryBootstrapStrategy,
                inspection = inspected.inspection,
                inspect = inspected.connection::inspectCameraVendorGalleryFunctionOnce,
                bootstrap = { inspection ->
                    inspected.connection.bootstrapCameraVendorGallerySessionOnce(inspection)
                },
            )
            val result = mediaSession(
                attempt.expectedIdentity,
                inspected.connection,
                attempt.plan.initialCatalogStrategy,
                acquired,
            )
            acquired(result.resource)
            result
        },
        cleanup = { resources, reason ->
            FujifilmProductionResourceCleanup.cleanup(resources, reason)
        },
    )

    private fun endpointDigest(value: String): String =
        CameraVendorBleTransferActivationPolicy.credentialReferenceDigest(value)
}

private data class DiscoveredScanHandle(
    val result: ScanResult,
    val record: CameraVendorPairedCameraRecord? = null,
) : FujifilmBackendHandle
private data class DirectDeviceHandle(
    val device: BluetoothDevice,
    val record: CameraVendorPairedCameraRecord,
) : FujifilmBackendHandle
private data class ResolvedEndpointHandle(val endpoint: FujifilmBackendHandle, val cameraID: String) : FujifilmBackendHandle
private data class BleHandshakeHandle(val handshake: CameraVendorBleHandshake) : FujifilmBackendHandle
private data class AuthorizedWifiHandle(
    val handshake: CameraVendorBleHandshake,
    val configuration: CameraVendorWifiNetworkConfiguration,
) : FujifilmBackendHandle
private data class AccessPointHandle(
    val handshake: CameraVendorBleHandshake,
    val configuration: CameraVendorWifiNetworkConfiguration,
) : FujifilmBackendHandle
private data class WifiNetworkHandle(
    val network: Network,
    val configuration: CameraVendorWifiNetworkConfiguration,
    val token: WifiRequestToken,
) : FujifilmBackendHandle
private data class PtpConnectionHandle(
    val connection: PtpConnection,
    val reopenForInitRetry: suspend () -> Unit = {},
) : FujifilmBackendHandle
private data class OpenPtpSessionHandle(val connection: PtpConnection) : FujifilmBackendHandle
private data class InspectedPtpSessionHandle(
    val connection: PtpConnection,
    val inspection: CameraVendorFunctionInspection?,
) : FujifilmBackendHandle

private data class BleHandshakeResource(
    val handshake: CameraVendorBleHandshake,
    val fence: FujifilmAttemptFence,
) : FujifilmClosableConnectionResource {
    override val resourceID = "ble:${fence.connectionSessionID}:${fence.generation}"
    override suspend fun close(reason: String) = handshake.disconnect()
}
private data class WifiNetworkResource(
    val connector: WifiConnector,
    val fence: FujifilmAttemptFence,
    val token: WifiRequestToken = WifiRequestToken(),
) : FujifilmClosableConnectionResource {
    override val resourceID = "wifi:${fence.connectionSessionID}:${fence.generation}"
    override suspend fun close(reason: String) {
        connector.recordConnectionDiagnostic("WiFi cleanup reason=$reason")
        connector.disconnect(token)
    }
}
private data class PtpTransportResource(
    val connection: PtpConnection,
    val fence: FujifilmAttemptFence,
) : FujifilmClosableConnectionResource {
    override val resourceID = "ptp-transport:${fence.connectionSessionID}:${fence.generation}"
    override val physicalOwnerID = "ptp:${fence.connectionSessionID}:${fence.generation}"
    override suspend fun close(reason: String) = connection.disconnect()
}
private data class PtpSessionResource(
    val connection: PtpConnection,
    val fence: FujifilmAttemptFence,
) : FujifilmClosableConnectionResource {
    override val resourceID = "ptp-session:${fence.connectionSessionID}:${fence.generation}"
    override val physicalOwnerID = "ptp:${fence.connectionSessionID}:${fence.generation}"
    override suspend fun close(reason: String) = connection.disconnect()
}

internal class DefaultFujifilmProtocolEngine(
    private val backend: FujifilmProtocolEngineBackend,
    private val telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
    private val telemetryContext: CameraRuntimeTelemetryContext? = null,
) : FujifilmProtocolEngine {
    init {
        require(telemetryContext != null || telemetry === CameraRuntimeTelemetrySink.NONE) {
            "protocol telemetry requires the owning Runtime context"
        }
    }

    override suspend fun discover(attempt: FujifilmConnectionAttempt): DiscoveredEndpoint =
        command(attempt, CameraConnectionBarrier.DISCOVERING) {
        requireResolvedFacts(attempt)
        val result = backend.discover(attempt)
        DiscoveredEndpoint(
            attempt.fence(),
            CameraConnectionEvidence.DiscoveryCompleted(revision(attempt), rule(attempt), result.endpointCount),
            result.handle,
        )
    }

    override suspend fun resolveIdentity(
        discovered: DiscoveredEndpoint,
        attempt: FujifilmConnectionAttempt,
    ): ResolvedCamera = from(discovered, attempt, CameraConnectionBarrier.IDENTITY_RESOLVED) {
        val result = backend.resolveIdentity(discovered.engineHandle, attempt)
        ResolvedCamera(
            attempt.fence(),
            CameraConnectionEvidence.IdentityResolved(
                revision(attempt), rule(attempt), result.cameraID,
                CameraBleEndpointEvidence(result.endpointDigest), result.compatibilityFamily,
                result.identityKind,
            ),
            result.handle,
        )
    }

    override suspend fun reconnectOrPair(camera: ResolvedCamera, attempt: FujifilmConnectionAttempt): BleSession =
        from(camera, attempt, CameraConnectionBarrier.PAIRED_OR_RECONNECTED) {
            val result = backend.reconnectOrPair(camera.engineHandle, attempt)
            attempt.acquired(result.resource)
            BleSession(
                attempt.fence(),
                CameraConnectionEvidence.PairedOrReconnected(
                    revision(attempt), rule(attempt), result.gattIdentity, result.targetRecordIdentity,
                    result.persistence, result.discoveredServices, result.discoveredCharacteristics,
                    result.advertisedServices, result.compatibilityFamily, result.modelName, result.firmwareVersion,
                ),
                result.resource,
                result.handle,
            )
        }

    override suspend fun authorizeTransfer(
        ble: BleSession,
        attempt: FujifilmConnectionAttempt,
    ): TransferAuthorization = from(ble, attempt, CameraConnectionBarrier.TRANSFER_AUTHORIZED) {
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
    ): CameraAccessPoint = from(authorization, attempt, CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY) {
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
    ): WifiBinding = from(accessPoint, attempt, CameraConnectionBarrier.WIFI_BOUND) {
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
    ): PtpTransport = from(wifi, attempt, CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED) {
        val result = backend.openPtpTransport(wifi.engineHandle, attempt)
        attempt.acquired(result.resource)
        require(result.networkHandleDigest == wifi.evidence.network.networkHandleDigest) {
            "PTP socket belongs to a different Network"
        }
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
    ): InitializedPtp = from(transport, attempt, CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED) {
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
    ): OpenCameraSession = from(initialized, attempt, CameraConnectionBarrier.PTP_SESSION_OPENED) {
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
    ): NegotiatedGalleryFunction = from(session, attempt, CameraConnectionBarrier.FUNCTION_NEGOTIATED) {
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
    ): FujifilmPreparedGallerySession = from(function, attempt, CameraConnectionBarrier.GALLERY_SESSION_PREPARED) {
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
        barrier: CameraConnectionBarrier,
        block: suspend () -> T,
    ): T = command(attempt, barrier) {
        input.fence.requireInputFor(attempt.expectedIdentity)
        requireResolvedFacts(attempt)
        block()
    }

    private suspend fun <T> command(
        attempt: FujifilmConnectionAttempt,
        barrier: CameraConnectionBarrier,
        block: suspend () -> T,
    ): T {
        val commandID = CameraRuntimeCorrelationID.of(UUID.randomUUID().toString())
        emitProtocolEvent(
            event = CameraRuntimeEvent.CONNECTION_BARRIER_STARTED,
            attempt = attempt,
            barrier = barrier,
            commandID = commandID,
            outcome = CameraRuntimeOutcome.ACCEPTED,
        )
        return try {
            block().also {
                emitProtocolEvent(
                    event = CameraRuntimeEvent.CONNECTION_BARRIER_COMPLETED,
                    attempt = attempt,
                    barrier = barrier,
                    commandID = commandID,
                    outcome = CameraRuntimeOutcome.SUCCESS,
                )
            }
        } catch (error: Throwable) {
            emitProtocolEvent(
                event = CameraRuntimeEvent.CONNECTION_BARRIER_FAILED,
                attempt = attempt,
                barrier = barrier,
                commandID = commandID,
                outcome = when (error) {
                    is kotlinx.coroutines.CancellationException -> CameraRuntimeOutcome.CANCELLED
                    is FujifilmInputFenceException, is FujifilmUnresolvedFactsException -> CameraRuntimeOutcome.REJECTED
                    else -> CameraRuntimeOutcome.FAILED
                },
                errorType = protocolErrorType(error),
            )
            throw error
        }
    }

    private fun requireResolvedFacts(attempt: FujifilmConnectionAttempt) {
        val unresolved = CameraConnectionPlanResolver.unresolvedRequiredFacts(
            attempt.facts,
            attempt.plan.requiredFacts,
        )
        if (unresolved.isNotEmpty()) {
            throw FujifilmUnresolvedFactsException(
                "connection plan requires unresolved compatibility facts: ${unresolved.joinToString()}",
            )
        }
    }

    private fun emitProtocolEvent(
        event: CameraRuntimeEvent,
        attempt: FujifilmConnectionAttempt,
        barrier: CameraConnectionBarrier,
        commandID: CameraRuntimeCorrelationID,
        outcome: CameraRuntimeOutcome,
        errorType: CameraRuntimeDiagnosticCode? = null,
    ) {
        val context = telemetryContext ?: return
        telemetry.emitSafely(
            CameraRuntimeLogEvent.create(
                event = event,
                context = context,
                owner = CameraRuntimeOwner.PROTOCOL_ENGINE,
                evidence = CameraRuntimeLogEvidence(
                    outcome = outcome,
                    transport = CameraRuntimeDiagnosticCode.of(attempt.expectedIdentity.transport.name),
                    commandType = CameraRuntimeDiagnosticCode.of(barrier.name),
                    errorType = errorType,
                ),
                correlations = CameraRuntimeCorrelationIDs(commandID = commandID),
            )
        )
    }

    private fun protocolErrorType(error: Throwable): CameraRuntimeDiagnosticCode =
        CameraRuntimeDiagnosticCode.of(
            when (error) {
                is FujifilmInputFenceException -> error.kind.name
                is FujifilmUnresolvedFactsException -> "UNRESOLVED_REQUIRED_FACTS"
                is kotlinx.coroutines.CancellationException -> "CANCELLED"
                is SocketTimeoutException, is TimeoutCancellationException -> "TIMEOUT"
                is FujifilmPtpInitWireException -> "PTP_INIT_WIRE_FAILURE"
                is java.io.IOException, is java.io.UncheckedIOException -> "IO_FAILURE"
                else -> "COMMAND_FAILED"
            },
        )

    private fun revision(attempt: FujifilmConnectionAttempt) = attempt.plan.revision
    private fun rule(attempt: FujifilmConnectionAttempt) =
        requireNotNull(attempt.plan.matchedRuleId) { "production engine requires a matched compatibility rule" }
}

private class FujifilmUnresolvedFactsException(message: String) : IllegalArgumentException(message)

package com.camtransfer.media.wifi

import com.camtransfer.ble.CameraVendorBleHandshake
import com.camtransfer.ble.CameraVendorBleScanner
import com.camtransfer.ble.CameraVendorBleProfile
import com.camtransfer.ble.CameraVendorBleTransferActivationPolicy
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.protocol.PtpConnection
import com.camtransfer.runtime.CameraConnectionOrchestratorContract
import com.camtransfer.runtime.CameraSessionFactory
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraSessionOpenContext
import com.camtransfer.runtime.connection.CameraCompatibilityEvidenceTier
import com.camtransfer.runtime.connection.CameraCompatibilityFamily
import com.camtransfer.runtime.connection.CameraCompatibilityFacts
import com.camtransfer.runtime.connection.CameraCompatibilityRegistry
import com.camtransfer.runtime.connection.CameraCompatibilityRule
import com.camtransfer.runtime.connection.ActivationStrategyID
import com.camtransfer.runtime.connection.CameraConnectionOrchestrator
import com.camtransfer.runtime.connection.CameraConnectionRetryPolicy
import com.camtransfer.runtime.connection.CameraConnectionStrategies
import com.camtransfer.runtime.connection.CameraConnectionTimeoutPolicy
import com.camtransfer.runtime.connection.CameraPairingPersistenceEvidence
import com.camtransfer.runtime.connection.CameraPairingAuthorizationFact
import com.camtransfer.runtime.connection.CameraPtpInitEvidence
import com.camtransfer.runtime.connection.CameraPtpTransport
import com.camtransfer.runtime.connection.CameraRequiredCompatibilityFact
import com.camtransfer.runtime.connection.CameraRuleProvenance
import com.camtransfer.runtime.connection.CameraSupportStatus
import com.camtransfer.runtime.connection.DefaultFujifilmProtocolEngine
import com.camtransfer.runtime.connection.FujifilmClosableConnectionResource
import com.camtransfer.runtime.connection.FujifilmPreparedGallerySessionResult
import com.camtransfer.runtime.connection.FujifilmProductionProtocolPrimitiveFactory
import com.camtransfer.runtime.connection.InitialCatalogStrategyID
import com.camtransfer.runtime.connection.PtpInitStrategyID
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.service.CameraVendorPairedCameraRecord
import com.camtransfer.service.gallery.PtpCameraGallerySource
import com.camtransfer.wifi.WifiConnector

internal const val PRODUCTION_WIFI_CLEANUP_MARGIN_MS = 5_000L

internal fun productionConnectionTimeoutPolicy() = CameraConnectionTimeoutPolicy(
    15_000L,
)

internal fun productionWifiAttemptTimeoutMillis(): Long =
    com.camtransfer.wifi.CameraVendorWifiJoinPolicy.AUTO_JOIN_TIMEOUT_MS + PRODUCTION_WIFI_CLEANUP_MARGIN_MS

internal data class VendorWifiRuntimeHandshakeLease(
    val handshake: CameraVendorBleHandshake,
    val reusable: Boolean,
)

internal data class VendorWifiProductionConnectionPrimitives(
    val scanner: CameraVendorBleScanner,
    val handshakeLease: (String) -> VendorWifiRuntimeHandshakeLease,
    val wifiConnector: WifiConnector,
    val connection: PtpConnection,
    val gallerySource: PtpCameraGallerySource,
    val pairingRecord: (String) -> CameraVendorPairedCameraRecord?,
    val ptpClientName: () -> String,
    val directBluetoothDevice: (String) -> android.bluetooth.BluetoothDevice,
    val preferCompressedDownloads: () -> Boolean,
    val bindTransportSession: (CameraSessionIdentity) -> Unit,
)

internal class VendorWifiCameraSessionFactory(
    private val orchestratorFactory: (CameraSessionOpenContext) -> CameraConnectionOrchestratorContract,
) : CameraSessionFactory {
    override fun createOrchestrator(context: CameraSessionOpenContext): CameraConnectionOrchestratorContract =
        orchestratorFactory(context)

    companion object {
        fun production(
            primitives: VendorWifiProductionConnectionPrimitives,
            telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
            telemetryContextProvider: (
                CameraSessionIdentity,
                CameraRuntimeExecutionState,
            ) -> CameraRuntimeTelemetryContext = { identity, executionState ->
                CameraRuntimeTelemetryContext(
                    sessionID = CameraRuntimeCorrelationID.of(identity.sessionID.toString()),
                    generation = identity.generation,
                    executionState = executionState,
                )
            },
        ): VendorWifiCameraSessionFactory = VendorWifiCameraSessionFactory { context ->
            val telemetryContext = telemetryContextProvider(
                context.identity,
                CameraRuntimeExecutionState.CONNECTING,
            )
            val handshakeLease = primitives.handshakeLease(context.expectedCameraID)
            val handshake = handshakeLease.handshake
            val engine = DefaultFujifilmProtocolEngine(
                FujifilmProductionProtocolPrimitiveFactory(
                    scanner = primitives.scanner,
                    handshake = handshake,
                    canReuseHandshake = { handshakeLease.reusable },
                    wifiConnector = primitives.wifiConnector,
                    ptpConnection = primitives.connection,
                    pairingRecordEvidence = { cameraID ->
                        val record = requireNotNull(primitives.pairingRecord(cameraID)) {
                            "paired camera record disappeared during connection"
                        }
                        CameraPairingPersistenceEvidence.RememberedRecordVerified(
                            CameraVendorBleTransferActivationPolicy.credentialReferenceDigest(record.cameraId),
                        )
                    },
                    mediaSession = { identity, connection, initialCatalogStrategy, acquired ->
                        primitives.bindTransportSession(identity)
                        val port = PtpVendorWifiMediaPort(
                            connection = connection,
                            gallerySource = primitives.gallerySource,
                            // Physical transport cleanup remains exclusively owned by the
                            // Orchestrator resources transferred through PreparedCameraSession.
                            closeTransport = { },
                        )
                        FujifilmPreparedGallerySessionResult(
                            identity = identity,
                            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
                            operations = VendorWifiTransportOperations(
                                identity = identity,
                                port = port,
                                initialCatalogStrategy = initialCatalogStrategy,
                                telemetry = telemetry,
                                telemetryContextProvider = {
                                    telemetryContextProvider(identity, CameraRuntimeExecutionState.GALLERY_READY)
                                },
                            ),
                            resource = LogicalGallerySessionResource(identity.sessionID.toString()).also(acquired),
                        )
                    },
                    ptpClientName = primitives.ptpClientName,
                    targetPairingRecord = primitives.pairingRecord,
                    directBluetoothDevice = primitives.directBluetoothDevice,
                    preferCompressedDownloads = primitives.preferCompressedDownloads,
                ).backend(),
                telemetry = telemetry,
                telemetryContext = telemetryContext,
            )
            val orchestrator = CameraConnectionOrchestrator(
                expectedCameraID = context.expectedCameraID,
                connectionSessionID = context.identity.sessionID,
                generation = context.identity.generation,
                isCurrent = { context.acceptsCallback(context.expectedCameraID) },
                initialFacts = CameraCompatibilityFacts(
                    bootstrap = true,
                    pairingAuthorization = primitives.pairingRecord(context.expectedCameraID)?.let {
                        CameraPairingAuthorizationFact.SATISFIED
                    },
                ),
                registry = productionCompatibilityRegistry(productionWifiAttemptTimeoutMillis()),
                engine = engine,
                timeoutPolicy = productionConnectionTimeoutPolicy(),
                onExecutionChanged = context::publishConnectionExecution,
                telemetry = telemetry,
            )
            CameraConnectionOrchestratorContract(orchestrator::connect)
        }

    }
}

internal fun productionCompatibilityRegistry(
    wifiAttemptTimeoutMillis: Long = productionWifiAttemptTimeoutMillis(),
): CameraCompatibilityRegistry {
    val legacyActivationCharacteristics = setOf(
        CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_CHAR,
        CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_EX_CHAR,
        CameraVendorBleProfile.IMAGE_RESIZE_SETTING_CHAR,
        CameraVendorBleProfile.LAUNCH_REQUEST_CHAR,
        CameraVendorBleProfile.AP_STATE_CHAR,
    )
    val modernActivationCharacteristics = setOf(
        CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_CHAR,
        CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_EX_CHAR,
        CameraVendorBleProfile.IMAGE_RESIZE_SETTING_CHAR,
        CameraVendorBleProfile.LAUNCH_REQUEST_CHAR,
        CameraVendorBleProfile.AP_STATE_CHAR,
    )
    val bootstrapStrategies = CameraConnectionStrategies.baseline(
        requiredFacts = setOf(CameraRequiredCompatibilityFact.PAIRING_WRITE_AUTHORIZATION),
    ).copy(
        retryPolicy = CameraConnectionRetryPolicy.DEFAULT.copy(
            wifiMaxAttempts = 3,
            attemptTimeoutMillisByBarrier = CameraConnectionRetryPolicy.DEFAULT.attemptTimeoutMillisByBarrier +
                (com.camtransfer.runtime.connection.CameraConnectionBarrier.WIFI_BOUND to wifiAttemptTimeoutMillis),
        ),
    )
    val gattStrategies = bootstrapStrategies.copy(
        requiredFacts = setOf(
            CameraRequiredCompatibilityFact.PAIRING_WRITE_AUTHORIZATION,
            CameraRequiredCompatibilityFact.COMPATIBILITY_FAMILY,
            CameraRequiredCompatibilityFact.GATT_CAPABILITIES,
        ),
    )
    val wireRequiredFacts = gattStrategies.requiredFacts + CameraRequiredCompatibilityFact.PTP_INIT
    val clientIpInitStrategies = gattStrategies.copy(
        initialCatalog = InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES_CLIENT_IP_INIT,
        requiredFacts = wireRequiredFacts,
    )
    val zeroIpInitStrategies = gattStrategies.copy(
        initialCatalog = InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES_ZERO_IP_INIT,
        requiredFacts = wireRequiredFacts,
    )
    return CameraCompatibilityRegistry(
        schemaVersion = 1,
        version = 1,
        rules = listOf(
            CameraCompatibilityRule(
                id = "android-current-family-baseline",
                evidenceTier = CameraCompatibilityEvidenceTier.BOOTSTRAP,
                bootstrapOnly = true,
                supportStatus = CameraSupportStatus.EXPERIMENTAL,
                provenance = CameraRuleProvenance(
                    source = "android-current-wire-baseline",
                    evidence = "wire-preserving production adapters",
                ),
                strategies = bootstrapStrategies,
            ),
            CameraCompatibilityRule(
                id = "android-legacy-gatt-baseline",
                evidenceTier = CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
                family = CameraCompatibilityFamily.LEGACY,
                requiredDiscoveredServices = setOf(CameraVendorBleProfile.LEGACY_PAIR_SERVICE),
                requiredDiscoveredCharacteristics = legacyActivationCharacteristics,
                supportStatus = CameraSupportStatus.EXPERIMENTAL,
                provenance = CameraRuleProvenance(
                    source = "android-current-wire-baseline",
                    evidence = "legacy pairing and transfer activation capabilities",
                ),
                strategies = gattStrategies.copy(
                    activation = ActivationStrategyID.LEGACY_IMAGE_TRANSFER,
                ),
            ),
            CameraCompatibilityRule(
                id = "android-modern-gatt-baseline",
                evidenceTier = CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
                family = CameraCompatibilityFamily.RED,
                requiredDiscoveredServices = setOf(CameraVendorBleProfile.MODERN_PAIR_SERVICE),
                requiredDiscoveredCharacteristics = modernActivationCharacteristics,
                supportStatus = CameraSupportStatus.EXPERIMENTAL,
                provenance = CameraRuleProvenance(
                    source = "android-current-wire-baseline",
                    evidence = "modern pairing and transfer activation capabilities",
                ),
                strategies = gattStrategies.copy(
                    activation = ActivationStrategyID.MODERN_IMAGE_TRANSFER,
                ),
            ),
            CameraCompatibilityRule(
                id = "android-vendor-legacy-client-ip-init",
                evidenceTier = CameraCompatibilityEvidenceTier.TYPED_WIRE_EVIDENCE,
                successfulInit = CameraPtpInitEvidence(
                    PtpInitStrategyID.VERIFIED_LEGACY_CLIENT_IP,
                    CameraPtpTransport.CAMERA_VENDOR_LEGACY,
                ),
                operationTransport = CameraPtpTransport.CAMERA_VENDOR_LEGACY,
                supportStatus = CameraSupportStatus.EXPERIMENTAL,
                provenance = CameraRuleProvenance(
                    source = "android-current-wire-baseline",
                    evidence = "accepted vendor PTP INIT with client IP GUID",
                ),
                strategies = clientIpInitStrategies,
            ),
            CameraCompatibilityRule(
                id = "android-vendor-legacy-zero-ip-init",
                evidenceTier = CameraCompatibilityEvidenceTier.TYPED_WIRE_EVIDENCE,
                successfulInit = CameraPtpInitEvidence(
                    PtpInitStrategyID.VERIFIED_LEGACY_ZERO_IP,
                    CameraPtpTransport.CAMERA_VENDOR_LEGACY,
                ),
                operationTransport = CameraPtpTransport.CAMERA_VENDOR_LEGACY,
                supportStatus = CameraSupportStatus.EXPERIMENTAL,
                provenance = CameraRuleProvenance(
                    source = "android-current-wire-baseline",
                    evidence = "accepted vendor PTP INIT without client IP GUID",
                ),
                strategies = zeroIpInitStrategies,
            ),
        ),
    )
}

private data class LogicalGallerySessionResource(
    val sessionID: String,
) : FujifilmClosableConnectionResource {
    override val resourceID: String = "gallery-session:$sessionID"
    override suspend fun close(reason: String) = Unit
}

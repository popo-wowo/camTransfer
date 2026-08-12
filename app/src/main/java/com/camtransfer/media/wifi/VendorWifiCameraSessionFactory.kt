package com.camtransfer.media.wifi

import com.camtransfer.ble.CameraVendorBleHandshake
import com.camtransfer.ble.CameraVendorBleScanner
import com.camtransfer.ble.CameraVendorBleProfile
import com.camtransfer.ble.CameraVendorBleTransferActivationPolicy
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.protocol.PtpConnection
import com.camtransfer.runtime.CameraConnectionOrchestratorContract
import com.camtransfer.runtime.CameraSessionFactory
import com.camtransfer.runtime.CameraSessionOpenContext
import com.camtransfer.runtime.connection.CameraCompatibilityEvidenceTier
import com.camtransfer.runtime.connection.CameraCompatibilityFacts
import com.camtransfer.runtime.connection.CameraCompatibilityRegistry
import com.camtransfer.runtime.connection.CameraCompatibilityRule
import com.camtransfer.runtime.connection.CameraConnectionOrchestrator
import com.camtransfer.runtime.connection.CameraConnectionRetryPolicy
import com.camtransfer.runtime.connection.CameraConnectionStrategies
import com.camtransfer.runtime.connection.CameraConnectionTimeoutPolicy
import com.camtransfer.runtime.connection.CameraPairingPersistenceEvidence
import com.camtransfer.runtime.connection.CameraRuleProvenance
import com.camtransfer.runtime.connection.CameraSupportStatus
import com.camtransfer.runtime.connection.DefaultFujifilmProtocolEngine
import com.camtransfer.runtime.connection.FujifilmClosableConnectionResource
import com.camtransfer.runtime.connection.FujifilmPreparedGallerySessionResult
import com.camtransfer.runtime.connection.FujifilmProductionProtocolPrimitiveFactory
import com.camtransfer.service.CameraVendorPairedCameraRecord
import com.camtransfer.service.gallery.PtpCameraGallerySource
import com.camtransfer.wifi.WifiConnector

internal const val PRODUCTION_WIFI_CLEANUP_MARGIN_MS = 5_000L

internal fun productionConnectionTimeoutPolicy() = CameraConnectionTimeoutPolicy(
    15_000L,
)

internal fun productionWifiAttemptTimeoutMillis(): Long =
    com.camtransfer.wifi.CameraVendorWifiJoinPolicy.AUTO_JOIN_TIMEOUT_MS + PRODUCTION_WIFI_CLEANUP_MARGIN_MS

internal data class VendorWifiProductionConnectionPrimitives(
    val scanner: CameraVendorBleScanner,
    val handshake: CameraVendorBleHandshake,
    val wifiConnector: WifiConnector,
    val connection: PtpConnection,
    val gallerySource: PtpCameraGallerySource,
    val pairingRecord: (String) -> CameraVendorPairedCameraRecord?,
    val ptpClientName: () -> String,
    val directBluetoothDevice: (String) -> android.bluetooth.BluetoothDevice,
    val preferCompressedDownloads: () -> Boolean,
)

internal class VendorWifiCameraSessionFactory(
    private val orchestratorFactory: (CameraSessionOpenContext) -> CameraConnectionOrchestratorContract,
) : CameraSessionFactory {
    override fun createOrchestrator(context: CameraSessionOpenContext): CameraConnectionOrchestratorContract =
        orchestratorFactory(context)

    companion object {
        fun production(
            primitives: VendorWifiProductionConnectionPrimitives,
        ): VendorWifiCameraSessionFactory = VendorWifiCameraSessionFactory { context ->
            val engine = DefaultFujifilmProtocolEngine(
                FujifilmProductionProtocolPrimitiveFactory(
                    scanner = primitives.scanner,
                    handshake = primitives.handshake,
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
                    mediaSession = { identity, connection, acquired ->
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
                            operations = VendorWifiTransportOperations(identity, port),
                            resource = LogicalGallerySessionResource(identity.sessionID.toString()).also(acquired),
                        )
                    },
                    ptpClientName = primitives.ptpClientName,
                    targetPairingRecord = primitives.pairingRecord,
                    directBluetoothDevice = primitives.directBluetoothDevice,
                    preferCompressedDownloads = primitives.preferCompressedDownloads,
                ).backend(),
            )
            val orchestrator = CameraConnectionOrchestrator(
                expectedCameraID = context.expectedCameraID,
                connectionSessionID = context.identity.sessionID,
                generation = context.identity.generation,
                isCurrent = { context.acceptsCallback(context.expectedCameraID) },
                initialFacts = CameraCompatibilityFacts(bootstrap = true),
                registry = productionCompatibilityRegistry(productionWifiAttemptTimeoutMillis()),
                engine = engine,
                timeoutPolicy = productionConnectionTimeoutPolicy(),
                onExecutionChanged = context::publishConnectionExecution,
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
    val productionStrategies = CameraConnectionStrategies.baseline().copy(
        retryPolicy = CameraConnectionRetryPolicy.DEFAULT.copy(
            attemptTimeoutMillisByBarrier = CameraConnectionRetryPolicy.DEFAULT.attemptTimeoutMillisByBarrier +
                (com.camtransfer.runtime.connection.CameraConnectionBarrier.WIFI_BOUND to wifiAttemptTimeoutMillis),
        ),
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
                strategies = productionStrategies,
            ),
            CameraCompatibilityRule(
                id = "android-legacy-gatt-baseline",
                evidenceTier = CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
                requiredDiscoveredServices = setOf(CameraVendorBleProfile.LEGACY_PAIR_SERVICE),
                requiredDiscoveredCharacteristics = legacyActivationCharacteristics,
                supportStatus = CameraSupportStatus.EXPERIMENTAL,
                provenance = CameraRuleProvenance(
                    source = "android-current-wire-baseline",
                    evidence = "legacy pairing and transfer activation capabilities",
                ),
                strategies = productionStrategies,
            ),
            CameraCompatibilityRule(
                id = "android-modern-gatt-baseline",
                evidenceTier = CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
                requiredDiscoveredServices = setOf(CameraVendorBleProfile.MODERN_PAIR_SERVICE),
                requiredDiscoveredCharacteristics = modernActivationCharacteristics,
                supportStatus = CameraSupportStatus.EXPERIMENTAL,
                provenance = CameraRuleProvenance(
                    source = "android-current-wire-baseline",
                    evidence = "modern pairing and transfer activation capabilities",
                ),
                strategies = productionStrategies,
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

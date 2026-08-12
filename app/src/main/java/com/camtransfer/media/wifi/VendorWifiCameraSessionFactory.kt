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

internal data class VendorWifiProductionConnectionPrimitives(
    val scanner: CameraVendorBleScanner,
    val handshake: CameraVendorBleHandshake,
    val wifiConnector: WifiConnector,
    val connection: PtpConnection,
    val gallerySource: PtpCameraGallerySource,
    val pairingRecord: (String) -> CameraVendorPairedCameraRecord?,
    val ptpClientName: () -> String,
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
                ).backend(),
            )
            val orchestrator = CameraConnectionOrchestrator(
                expectedCameraID = context.expectedCameraID,
                connectionSessionID = context.identity.sessionID,
                generation = context.identity.generation,
                isCurrent = { context.acceptsCallback(context.expectedCameraID) },
                initialFacts = CameraCompatibilityFacts(bootstrap = true),
                registry = productionRegistry(),
                engine = engine,
                timeoutPolicy = CameraConnectionTimeoutPolicy(15_000),
            )
            CameraConnectionOrchestratorContract(orchestrator::connect)
        }

        private fun productionRegistry() = CameraCompatibilityRegistry(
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
                    strategies = CameraConnectionStrategies.baseline(),
                ),
                CameraCompatibilityRule(
                    id = "android-legacy-gatt-baseline",
                    evidenceTier = CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
                    requiredDiscoveredServices = setOf(CameraVendorBleProfile.LEGACY_PAIR_SERVICE),
                    supportStatus = CameraSupportStatus.EXPERIMENTAL,
                    provenance = CameraRuleProvenance(
                        source = "android-current-wire-baseline",
                        evidence = "legacy pairing service capability",
                    ),
                    strategies = CameraConnectionStrategies.baseline(),
                ),
                CameraCompatibilityRule(
                    id = "android-modern-gatt-baseline",
                    evidenceTier = CameraCompatibilityEvidenceTier.GATT_CAPABILITIES,
                    requiredDiscoveredServices = setOf(CameraVendorBleProfile.MODERN_PAIR_SERVICE),
                    supportStatus = CameraSupportStatus.EXPERIMENTAL,
                    provenance = CameraRuleProvenance(
                        source = "android-current-wire-baseline",
                        evidence = "modern pairing service capability",
                    ),
                    strategies = CameraConnectionStrategies.baseline(),
                ),
            ),
        )
    }
}

private data class LogicalGallerySessionResource(
    val sessionID: String,
) : FujifilmClosableConnectionResource {
    override val resourceID: String = "gallery-session:$sessionID"
    override suspend fun close(reason: String) = Unit
}

package com.camtransfer.runtime.connection

import com.camtransfer.ble.CameraVendorBleProfile
import java.io.File
import com.camtransfer.media.wifi.productionCompatibilityRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.test.runTest

class DynamicProductionStrategyClosureTest {
    @Test
    fun productionRegistrySelectsDistinctDeclaredActivationStrategiesFromLiveGattFacts() {
        val registry = productionCompatibilityRegistry(wifiAttemptTimeoutMillis = 45_000L)
        val requiredActivationCharacteristics = setOf(
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_CHAR,
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_EX_CHAR,
            CameraVendorBleProfile.IMAGE_RESIZE_SETTING_CHAR,
            CameraVendorBleProfile.LAUNCH_REQUEST_CHAR,
            CameraVendorBleProfile.AP_STATE_CHAR,
        )

        val legacy = CameraConnectionPlanResolver.resolve(
            CameraCompatibilityFacts(
                pairingAuthorization = CameraPairingAuthorizationFact.SATISFIED,
                compatibilityFamily = CameraCompatibilityFamily.LEGACY,
                discoveredServices = setOf(CameraVendorBleProfile.LEGACY_PAIR_SERVICE),
                discoveredCharacteristics = requiredActivationCharacteristics,
            ),
            registry,
        ).plan
        val modern = CameraConnectionPlanResolver.resolve(
            CameraCompatibilityFacts(
                pairingAuthorization = CameraPairingAuthorizationFact.SATISFIED,
                compatibilityFamily = CameraCompatibilityFamily.RED,
                discoveredServices = setOf(CameraVendorBleProfile.MODERN_PAIR_SERVICE),
                discoveredCharacteristics = requiredActivationCharacteristics,
            ),
            registry,
        ).plan

        assertEquals(ActivationStrategyID.LEGACY_IMAGE_TRANSFER, legacy.activationStrategy)
        assertEquals(ActivationStrategyID.MODERN_IMAGE_TRANSFER, modern.activationStrategy)
        assertNotEquals(legacy.activationStrategy, modern.activationStrategy)
    }

    @Test
    fun uniqueGattServiceCanSelectActivationWhenProtocolFamilyProbeIsUnreadable() {
        val registry = productionCompatibilityRegistry(wifiAttemptTimeoutMillis = 45_000L)
        val requiredActivationCharacteristics = setOf(
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_CHAR,
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_EX_CHAR,
            CameraVendorBleProfile.IMAGE_RESIZE_SETTING_CHAR,
            CameraVendorBleProfile.LAUNCH_REQUEST_CHAR,
            CameraVendorBleProfile.AP_STATE_CHAR,
        )

        val decision = CameraConnectionPlanResolver.resolve(
            CameraCompatibilityFacts(
                pairingAuthorization = CameraPairingAuthorizationFact.SATISFIED,
                compatibilityFamily = null,
                discoveredServices = setOf(CameraVendorBleProfile.MODERN_PAIR_SERVICE),
                discoveredCharacteristics = requiredActivationCharacteristics,
            ),
            registry,
        )

        assertEquals(ActivationStrategyID.MODERN_IMAGE_TRANSFER, decision.plan.activationStrategy)
        assertEquals(CameraSupportStatus.EXPERIMENTAL, decision.plan.supportStatus)
    }

    @Test
    fun productionRegistrySelectsDistinctDeclaredCatalogStrategiesFromLiveWireFacts() {
        val registry = productionCompatibilityRegistry(wifiAttemptTimeoutMillis = 45_000L)
        val requiredActivationCharacteristics = setOf(
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_CHAR,
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_EX_CHAR,
            CameraVendorBleProfile.IMAGE_RESIZE_SETTING_CHAR,
            CameraVendorBleProfile.LAUNCH_REQUEST_CHAR,
            CameraVendorBleProfile.AP_STATE_CHAR,
        )

        val clientIp = CameraConnectionPlanResolver.resolve(
            CameraCompatibilityFacts(
                pairingAuthorization = CameraPairingAuthorizationFact.SATISFIED,
                compatibilityFamily = CameraCompatibilityFamily.LEGACY,
                discoveredServices = setOf(CameraVendorBleProfile.LEGACY_PAIR_SERVICE),
                discoveredCharacteristics = requiredActivationCharacteristics,
                successfulInit = CameraPtpInitEvidence(
                    PtpInitStrategyID.VERIFIED_LEGACY_CLIENT_IP,
                    CameraPtpTransport.CAMERA_VENDOR_LEGACY,
                ),
                operationTransport = CameraPtpTransport.CAMERA_VENDOR_LEGACY,
            ),
            registry,
        ).plan
        val zeroIp = CameraConnectionPlanResolver.resolve(
            CameraCompatibilityFacts(
                pairingAuthorization = CameraPairingAuthorizationFact.SATISFIED,
                compatibilityFamily = CameraCompatibilityFamily.LEGACY,
                discoveredServices = setOf(CameraVendorBleProfile.LEGACY_PAIR_SERVICE),
                discoveredCharacteristics = requiredActivationCharacteristics,
                successfulInit = CameraPtpInitEvidence(
                    PtpInitStrategyID.VERIFIED_LEGACY_ZERO_IP,
                    CameraPtpTransport.CAMERA_VENDOR_LEGACY,
                ),
                operationTransport = CameraPtpTransport.CAMERA_VENDOR_LEGACY,
            ),
            registry,
        ).plan

        assertEquals(InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES_CLIENT_IP_INIT, clientIp.initialCatalogStrategy)
        assertEquals(InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES_ZERO_IP_INIT, zeroIp.initialCatalogStrategy)
        assertNotEquals(clientIp.initialCatalogStrategy, zeroIp.initialCatalogStrategy)
    }

    @Test
    fun everyDeclaredPlanStrategyDispatchesAndUnknownFailsBeforeWireMutation() = runTest {
        var wireMutations = 0
        val activationDispatches = mutableListOf<FujifilmActivationDispatch>()
        val catalogDispatches = mutableListOf<FujifilmInitialCatalogDispatch>()

        FujifilmBleStrategyDispatcher.pairing(PairingStrategyID.VERIFIED_IMAGE_TRANSFER) { wireMutations += 1 }
        FujifilmBleStrategyDispatcher.activation(ActivationStrategyID.LEGACY_IMAGE_TRANSFER) {
            activationDispatches += it
            wireMutations += 1
        }
        FujifilmBleStrategyDispatcher.activation(ActivationStrategyID.MODERN_IMAGE_TRANSFER) {
            activationDispatches += it
            wireMutations += 1
        }
        val ptpVariants = listOf(
            PtpInitStrategyID.VERIFIED_LEGACY_CLIENT_IP,
            PtpInitStrategyID.VERIFIED_LEGACY_ZERO_IP,
        )
        ptpVariants.forEach { variant ->
            FujifilmPtpInitStrategyDispatcher.initialize(
                sequence = PtpInitStrategyID.VERIFIED_LEGACY_SEQUENCE,
                variant = variant,
                reopenTransport = { },
                initialize = { wireMutations += 1 },
            )
        }
        FujifilmGalleryStrategyDispatcher.inspect(SessionNegotiationStrategyID.NOT_REQUIRED_CURRENT_BASELINE) {
            wireMutations += 1
            error("not required must not inspect")
        }
        val requiredInspection = FujifilmGalleryStrategyDispatcher.inspect(
            SessionNegotiationStrategyID.CAMERA_VENDOR_OFFICIAL_GALLERY,
        ) {
            wireMutations += 1
            testInspection()
        }
        FujifilmGalleryStrategyDispatcher.bootstrap(
            strategy = GalleryBootstrapStrategyID.CURRENT_BASELINE,
            inspection = requiredInspection.inspection,
            inspect = { wireMutations += 1; testInspection() },
            bootstrap = { wireMutations += 1 },
        )
        FujifilmGalleryStrategyDispatcher.bootstrap(
            strategy = GalleryBootstrapStrategyID.NOT_REQUIRED_CURRENT_BASELINE,
            inspection = null,
            inspect = { wireMutations += 1; error("not required must not inspect") },
            bootstrap = { wireMutations += 1 },
        )
        FujifilmInitialCatalogStrategyDispatcher.query(InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES) {
            catalogDispatches += it
            wireMutations += 1
        }
        assertEquals(8, wireMutations)
        assertEquals(
            listOf(ActivationStrategyID.LEGACY_IMAGE_TRANSFER, ActivationStrategyID.MODERN_IMAGE_TRANSFER),
            activationDispatches.map { it.strategy },
        )
        assertEquals(
            listOf(FujifilmActivationPrimitive.LEGACY_IMAGE_TRANSFER, FujifilmActivationPrimitive.MODERN_IMAGE_TRANSFER),
            activationDispatches.map { it.primitive },
        )
        assertEquals(listOf(InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES), catalogDispatches.map { it.strategy })
        assertEquals(FujifilmInitialCatalogPrimitive.VENDOR_SPECIFIED_HANDLES, catalogDispatches.single().primitive)

        val beforeUnknown = wireMutations
        val failures = listOf(
            runCatching { FujifilmBleStrategyDispatcher.pairing(PairingStrategyID("unknown")) { wireMutations += 1 } }.exceptionOrNull(),
            runCatching { FujifilmBleStrategyDispatcher.activation(ActivationStrategyID("unknown")) { _ -> wireMutations += 1 } }.exceptionOrNull(),
            runCatching { FujifilmInitialCatalogStrategyDispatcher.query(InitialCatalogStrategyID("unknown")) { _ -> wireMutations += 1 } }.exceptionOrNull(),
        )

        assertTrue(failures.all { it is FujifilmProtocolStrategyException })
        assertEquals(beforeUnknown, wireMutations)
    }

    @Test
    fun everyRegisteredInitialCatalogIdProducesAnAuditableDispatchWithoutInventingNewWireCommands() {
        val strategies = listOf(
            InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES,
            InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES_CLIENT_IP_INIT,
            InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES_ZERO_IP_INIT,
        )

        val dispatches = strategies.map(FujifilmInitialCatalogStrategyDispatcher::select)

        assertEquals(strategies, dispatches.map { it.strategy })
        assertTrue(dispatches.all { it.primitive == FujifilmInitialCatalogPrimitive.VENDOR_SPECIFIED_HANDLES })
    }

    @Test
    fun unknownPtpInitSequenceFailsTypedBeforeAnyBackendMutation() = runTest {
        var backendMutations = 0

        val failure = runCatching {
            val variants = FujifilmPtpInitStrategyDispatcher.sequence(PtpInitStrategyID("unknown-ptp-sequence"))
            variants.forEach { (strategyID, _) ->
                FujifilmPtpInitStrategyDispatcher.initialize(
                    sequence = PtpInitStrategyID("unknown-ptp-sequence"),
                    variant = PtpInitStrategyID(strategyID),
                    reopenTransport = { backendMutations += 1 },
                    initialize = { backendMutations += 1 },
                )
            }
        }.exceptionOrNull()

        assertTrue(failure is FujifilmProtocolStrategyException)
        assertEquals("PTP INIT sequence", (failure as FujifilmProtocolStrategyException).strategyKind)
        assertEquals("unknown-ptp-sequence", failure.strategyID)
        assertEquals(0, backendMutations)
    }

    private fun testInspection() = com.camtransfer.protocol.CameraVendorFunctionInspection(
        functionMode = 1u,
        firstFunctionVersion = 1u,
        cameraFunctionVersion = 2u,
        selectedFunctionVersion = 2u,
    )

    @Test
    fun productionConnectionPackagesHaveNoCameraModelNameControlFlow() {
        val sourceRoots = listOf(
            File("src/main/java/com/camtransfer/runtime/connection"),
            File("src/main/java/com/camtransfer/media/wifi"),
        )
        val forbiddenModelNames = Regex("X-T5|X-M5|X-E5|GFX", RegexOption.IGNORE_CASE)

        val violations = sourceRoots
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .flatMap { file ->
                file.readLines().mapIndexedNotNull { index, line ->
                    if (forbiddenModelNames.containsMatchIn(line)) {
                        "${file.path}:${index + 1}:$line"
                    } else {
                        null
                    }
                }
            }

        assertEquals(emptyList<String>(), violations)
    }
}

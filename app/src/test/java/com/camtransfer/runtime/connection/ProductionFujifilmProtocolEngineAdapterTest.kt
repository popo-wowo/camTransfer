package com.camtransfer.runtime.connection

import com.camtransfer.ble.CameraVendorBleProfile
import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraCatalogSnapshot
import com.camtransfer.media.CameraCommandContext
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.media.PhysicalCleanupOutcome
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.media.wifi.PRODUCTION_WIFI_CLEANUP_MARGIN_MS
import com.camtransfer.media.wifi.productionConnectionTimeoutPolicy
import com.camtransfer.media.wifi.productionWifiAttemptTimeoutMillis
import com.camtransfer.service.CameraVendorPairedCameraRecord
import java.util.UUID
import java.net.SocketTimeoutException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductionFujifilmProtocolEngineAdapterTest {
    @Test
    fun productionEndpointDispatcherUsesDirectAddressBeforeScanAndInvokesOnePrimitivePerAttempt() = runTest {
        val calls = mutableListOf<String>()
        val record = pairedRecord("camera-a", "Camera A", "AA:BB:CC:DD:EE:01")

        val direct = FujifilmProductionEndpointDispatcher.discover(
            BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS,
            record,
            directAddress = { address -> calls += "direct:$address"; Handle("direct") },
            officialScan = { calls += "scan"; Handle("scan") },
        )
        val scan = FujifilmProductionEndpointDispatcher.discover(
            BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN,
            record,
            directAddress = { address -> calls += "direct:$address"; Handle("direct") },
            officialScan = { calls += "scan"; Handle("scan") },
        )

        assertEquals(Handle("direct"), direct)
        assertEquals(Handle("scan"), scan)
        assertEquals(listOf("direct:AA:BB:CC:DD:EE:01", "scan"), calls)
    }

    @Test
    fun productionEndpointAttemptsUseDocumentedDirectAndScanTimeouts() {
        assertEquals(
            com.camtransfer.ble.CameraVendorBleReconnectPolicy.REMEMBERED_DIRECT_CONNECT_TIMEOUT_MS,
            productionBleEndpointTimeoutMillis(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS),
        )
        assertEquals(
            com.camtransfer.ble.CameraVendorBleReconnectPolicy.REMEMBERED_RECONNECT_SCAN_TIMEOUT_MS,
            productionBleEndpointTimeoutMillis(BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN),
        )
    }

    @Test
    fun addresslessRecordAndRemoteDeviceFailureBecomeTypedDirectFailuresEligibleForScanFallback() = runTest {
        val addressless = pairedRecord("camera-a", "Camera A", null)
        val addressFailure = runCatching {
            FujifilmProductionEndpointDispatcher.discover(
                BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS,
                addressless,
                directAddress = { Handle("direct") },
                officialScan = { Handle("scan") },
            )
        }.exceptionOrNull()
        val remoteFailure = runCatching {
            FujifilmProductionEndpointDispatcher.discover(
                BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS,
                pairedRecord("camera-a", "Camera A", "not-a-valid-address"),
                directAddress = { error("invalid Bluetooth address") },
                officialScan = { Handle("scan") },
            )
        }.exceptionOrNull()

        assertTrue(addressFailure is FujifilmBleEndpointAttemptException)
        assertEquals(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS, (addressFailure as FujifilmBleEndpointAttemptException).strategy)
        assertTrue(remoteFailure is FujifilmBleEndpointAttemptException)
        assertEquals(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS, (remoteFailure as FujifilmBleEndpointAttemptException).strategy)
    }

    @Test
    fun officialScanNameOnlySelectionFailsClosedEvenWithOneAdvertisement() {
        val record = pairedRecord("camera-a", "Same Camera", null)
        val one = runCatching {
            FujifilmOfficialScanCandidateSelector.select(
                record,
                listOf(FujifilmBleAdvertisement("Same Camera", "AA:BB:CC:DD:EE:01")),
            )
        }.exceptionOrNull()
        val ambiguous = runCatching {
            FujifilmOfficialScanCandidateSelector.select(
                record,
                listOf(
                    FujifilmBleAdvertisement("Same Camera", "AA:BB:CC:DD:EE:01"),
                    FujifilmBleAdvertisement("Same Camera", "AA:BB:CC:DD:EE:02"),
                ),
            )
        }.exceptionOrNull()
        val missing = runCatching {
            FujifilmOfficialScanCandidateSelector.select(record, emptyList())
        }.exceptionOrNull()

        assertTrue(one is FujifilmBleEndpointAttemptException)
        assertTrue(ambiguous is FujifilmBleEndpointAttemptException)
        assertTrue(missing is FujifilmBleEndpointAttemptException)
    }

    @Test
    fun officialScanAddressSelectionStillRequiresExactRememberedAddress() {
        val record = pairedRecord("camera-a", "Stored Name", "AA:BB:CC:DD:EE:02")

        val selected = FujifilmOfficialScanCandidateSelector.select(
            record,
            listOf(
                FujifilmBleAdvertisement("Stored Name", "AA:BB:CC:DD:EE:01"),
                FujifilmBleAdvertisement("Different Name", "AA:BB:CC:DD:EE:02"),
            ),
        )

        assertEquals("AA:BB:CC:DD:EE:02", selected.bluetoothAddress)
    }

    @Test
    fun productionOfficialScanCollectorRejectsNameOnlyBeforeConsumingAdvertisements() = runTest {
        val record = pairedRecord("camera-a", "Same Camera", null)
        var emissions = 0
        val failure = runCatching {
            FujifilmOfficialScanCandidateCollector.select(
                record,
                flow {
                    emissions += 1
                    emit(FujifilmOfficialScanObservation(
                        FujifilmBleAdvertisement("Same Camera", "AA:BB:CC:DD:EE:01"),
                        "one",
                    ))
                },
            )
        }.exceptionOrNull()

        assertTrue(failure is FujifilmBleEndpointAttemptException)
        assertEquals(0, emissions)
    }

    @Test
    fun endpointRouteBudgetSeparatesScanWindowFromGattHandshakeBudget() {
        assertTrue(
            productionBleEndpointRouteTimeoutMillis(BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS) >=
                com.camtransfer.ble.CameraVendorBleReconnectPolicy.REMEMBERED_DIRECT_CONNECT_TIMEOUT_MS +
                    PRODUCTION_BLE_GATT_HANDSHAKE_BUDGET_MS + PRODUCTION_BLE_ROUTE_MARGIN_MS,
        )
        assertTrue(
            productionBleEndpointRouteTimeoutMillis(BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN) >=
                com.camtransfer.ble.CameraVendorBleReconnectPolicy.REMEMBERED_RECONNECT_SCAN_TIMEOUT_MS +
                    PRODUCTION_BLE_GATT_HANDSHAKE_BUDGET_MS + PRODUCTION_BLE_ROUTE_MARGIN_MS,
        )
    }

    @Test
    fun officialScanWithoutExactAddressMatchStopsAtTwelveSecondStageTimeout() = runTest {
        val record = pairedRecord("camera-a", "Stored", "AA:BB:CC:DD:EE:01")

        val failure = runCatching {
            FujifilmOfficialScanCandidateCollector.select(
                record,
                flow<FujifilmOfficialScanObservation<FujifilmBleAdvertisement>> { awaitCancellation() },
            )
        }.exceptionOrNull()

        assertTrue(failure is FujifilmBleEndpointAttemptException)
        assertEquals(
            com.camtransfer.ble.CameraVendorBleReconnectPolicy.REMEMBERED_RECONNECT_SCAN_TIMEOUT_MS,
            currentTime,
        )
    }

    @Test
    fun productionWifiHandoffPreservesBleReleaseDelayAndThirtySecondJoinTimeout() = runTest {
        val calls = mutableListOf<String>()

        FujifilmProductionWifiHandoff.execute(
            disconnectBle = { calls += "disconnect" },
            delay = { millis -> calls += "delay:$millis" },
            connectWifi = { timeout -> calls += "connect:$timeout" },
        )

        assertEquals(
            listOf(
                "disconnect",
                "delay:${com.camtransfer.ble.CameraVendorBleTransferActivationPolicy.BLUETOOTH_RELEASE_DELAY_MS}",
                "connect:${com.camtransfer.wifi.CameraVendorWifiJoinPolicy.AUTO_JOIN_TIMEOUT_MS}",
            ),
            calls,
        )
        assertTrue(
            productionWifiAttemptTimeoutMillis() >=
                com.camtransfer.wifi.CameraVendorWifiJoinPolicy.AUTO_JOIN_TIMEOUT_MS + PRODUCTION_WIFI_CLEANUP_MARGIN_MS,
        )
        assertEquals(15_000L, productionConnectionTimeoutPolicy().attemptTimeoutMillis)
    }

    @Test
    fun productionActivationForwardsBothCompressedAndOriginalPreferencesToWire() = runTest {
        val payloads = mutableListOf<ByteArray>()

        for (preferCompressed in listOf(true, false)) {
            FujifilmProductionActivation.execute(
                preferCompressedDownloads = preferCompressed,
                write = { preference ->
                    payloads += com.camtransfer.ble.CameraVendorBleTransferActivationPolicy
                        .galleryActivationResizePayload(preference)
                },
                awaitReady = {},
            )
        }

        assertEquals(listOf("01", "00"), payloads.map { it.joinToString("") { byte -> "%02x".format(byte) } })
    }

    @Test
    fun targetRecordMatcherSkipsWrongFirstCameraAndAcceptsCorrectSecond() {
        val target = pairedRecord(
            cameraID = "SERIAL_CANONICAL",
            deviceName = "Stored Camera Name",
            bluetoothAddress = "AA:BB:CC:DD:EE:02",
        )
        val advertisements = listOf(
            FujifilmBleAdvertisement("Wrong First", "AA:BB:CC:DD:EE:01"),
            FujifilmBleAdvertisement("Different Advert Name", "AA:BB:CC:DD:EE:02"),
        )

        val selected = advertisements.firstOrNull { FujifilmTargetPairingRecordMatcher.matches(target, it) }

        assertEquals("AA:BB:CC:DD:EE:02", selected?.bluetoothAddress)
    }

    @Test
    fun targetRecordMatcherRejectsNameOnlyWhenRecordHasNoAddress() {
        val target = pairedRecord(
            cameraID = "SERIAL_CANONICAL",
            deviceName = "Stored Camera Name",
            bluetoothAddress = null,
        )

        assertFalse(
            FujifilmTargetPairingRecordMatcher.matches(
                target,
                FujifilmBleAdvertisement("Stored Camera Name", "AA:BB:CC:DD:EE:02"),
            ),
        )
        assertFalse(
            FujifilmTargetPairingRecordMatcher.matches(
                target,
                FujifilmBleAdvertisement("Another Camera", "AA:BB:CC:DD:EE:03"),
            ),
        )
    }

    @Test
    fun redAdvertisementChecksSelectedAddressServiceAndAdvertisedIdentity() {
        val target = pairedRecord("serial-camera", "camera", "AA:00:00:00:00:02").copy(serialNumber = "serial12345")
        val red = FujifilmBleAdvertisement("camera", "AA:00:00:00:00:02", "12345", red = true, connectedRedService = true)
        assertTrue(FujifilmTargetPairingRecordMatcher.matches(target, red))
        assertFalse(FujifilmTargetPairingRecordMatcher.matches(target, red.copy(bluetoothAddress = "AA:00:00:00:00:01")))
        assertFalse(FujifilmTargetPairingRecordMatcher.matches(target, red.copy(redSerialSuffix = "12346")))
        assertFalse(FujifilmTargetPairingRecordMatcher.matches(target, red.copy(deviceName = "other")))
        assertFalse(FujifilmTargetPairingRecordMatcher.matches(target, red.copy(connectedRedService = false)))
    }

    @Test
    fun gattWriteFailureStopsBeforeAccessPointWait() = runTest {
        var waited = false
        val failure = runCatching {
            FujifilmProductionActivation.execute(false, { error("write rejected") }, { waited = true })
        }.exceptionOrNull() as CameraConnectionException
        assertEquals(CameraConnectionFailureKind.BLE_CONNECTION_FAILED, failure.failure.kind)
        assertEquals(CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY, failure.failure.barrier)
        assertFalse(waited)
    }

    @Test
    fun revokedBluetoothPermissionFallsBackToScanRecordName() {
        assertEquals(
            "Scan Record Camera",
            FujifilmBleAdvertisementNameResolver.resolve(
                deviceName = { throw SecurityException("permission revoked") },
                scanRecordName = "Scan Record Camera",
            ),
        )
    }

    @Test
    fun targetRecordWithoutAddressRejectsAmbiguousSameNameAdvertisements() {
        val target = pairedRecord(
            cameraID = "SERIAL_CANONICAL",
            deviceName = "Same Camera Name",
            bluetoothAddress = null,
        )
        val matches = listOf(
            FujifilmBleAdvertisement("Same Camera Name", "AA:BB:CC:DD:EE:01"),
            FujifilmBleAdvertisement("Same Camera Name", "AA:BB:CC:DD:EE:02"),
        ).filter { FujifilmTargetPairingRecordMatcher.matches(target, it) }

        assertEquals(0, matches.size)
        assertEquals(null, FujifilmTargetPairingRecordMatcher.requireUnique(target, matches))
    }

    @Test
    fun pairingAndActivationDispatchRejectUnknownStrategiesBeforeWire() = runTest {
        var wireCalls = 0

        listOf(PairingStrategyID.UNSUPPORTED, PairingStrategyID("unknown-pairing")).forEach { strategy ->
            val failure = runCatching {
                FujifilmBleStrategyDispatcher.pairing(strategy) { wireCalls += 1 }
            }.exceptionOrNull()
            assertTrue(failure is FujifilmProtocolStrategyException)
        }
        listOf(ActivationStrategyID.UNSUPPORTED, ActivationStrategyID("unknown-activation")).forEach { strategy ->
            val failure = runCatching {
                FujifilmBleStrategyDispatcher.activation(strategy) { _ -> wireCalls += 1 }
            }.exceptionOrNull()
            assertTrue(failure is FujifilmProtocolStrategyException)
        }
        assertEquals(0, wireCalls)
    }

    @Test
    fun ptpInitDispatcherKeepsFirstTransportAndReopensOnlyBeforeFallbackVariant() = runTest {
        var reopenCalls = 0
        val initialized = mutableListOf<String>()
        val sequence = PtpInitStrategyID("current-baseline-sequence")

        FujifilmPtpInitStrategyDispatcher.initialize(
            sequence,
            PtpInitStrategyID("current-baseline-client-ip"),
            reopenTransport = { reopenCalls += 1 },
            initialize = { initialized += it.value },
        )
        assertEquals(0, reopenCalls)

        FujifilmPtpInitStrategyDispatcher.initialize(
            sequence,
            PtpInitStrategyID("current-baseline-zero-ip"),
            reopenTransport = { reopenCalls += 1 },
            initialize = { initialized += it.value },
        )

        assertEquals(1, reopenCalls)
        assertEquals(
            listOf("current-baseline-client-ip", "current-baseline-zero-ip"),
            initialized,
        )
    }

    @Test
    fun productionPtpInitBoundaryDoesNotWrapUnexpectedProgrammingFailure() = runTest {
        val unexpected = IllegalStateException("adapter programming error")

        val failure = runCatching {
            FujifilmPtpInitWireBoundary.run(PtpInitStrategyID("current-baseline-client-ip")) {
                throw unexpected
            }
        }.exceptionOrNull()

        assertTrue(failure === unexpected)
    }

    @Test
    fun productionPtpInitBoundaryWrapsOnlyTypedProtocolRejectionAndSocketTimeout() = runTest {
        val rejected = runCatching {
            FujifilmPtpInitWireBoundary.run(PtpInitStrategyID("current-baseline-client-ip")) {
                throw com.camtransfer.protocol.PtpInitRejectedException("invalid INIT ACK")
            }
        }.exceptionOrNull()
        val timedOut = runCatching {
            FujifilmPtpInitWireBoundary.run(PtpInitStrategyID("current-baseline-client-ip")) {
                throw SocketTimeoutException("read timed out")
            }
        }.exceptionOrNull()

        assertTrue(rejected is FujifilmPtpInitWireException)
        assertTrue(rejected?.cause is com.camtransfer.protocol.PtpInitRejectedException)
        assertTrue(timedOut is FujifilmPtpInitWireException)
        assertTrue(timedOut?.cause is SocketTimeoutException)
    }

    @Test
    fun missingTargetRecordOrAdvertisementFailsSafelyWithoutSelectingAnotherCamera() {
        val records = listOf(pairedRecord("camera-b", "Camera B", "AA:BB:CC:DD:EE:02"))
        var connectCalls = 0

        val target = records.firstOrNull { it.cameraId == "camera-a" }
        val selected = target?.let { record ->
            listOf(FujifilmBleAdvertisement("Camera B", "AA:BB:CC:DD:EE:02"))
                .firstOrNull { FujifilmTargetPairingRecordMatcher.matches(record, it) }
        }
        if (selected != null) connectCalls += 1

        assertEquals(null, target)
        assertEquals(null, selected)
        assertEquals(0, connectCalls)
    }

    @Test
    fun baselineNegotiationIsTypedNotRequiredWithZeroWireOperations() = runTest {
        var inspections = 0

        val dispatch = FujifilmGalleryStrategyDispatcher.inspect(
            SessionNegotiationStrategyID.NOT_REQUIRED_CURRENT_BASELINE,
        ) {
            inspections += 1
            testInspection()
        }

        assertEquals(0, inspections)
        assertTrue(dispatch.outcome is CameraNegotiationOutcome.NotRequired)
        assertEquals(null, dispatch.inspection)
    }

    @Test
    fun executableNegotiationAndBootstrapDispatchEachSplitPrimitiveExactlyOnce() = runTest {
        var inspections = 0
        var bootstraps = 0

        val negotiation = FujifilmGalleryStrategyDispatcher.inspect(
            SessionNegotiationStrategyID.CAMERA_VENDOR_OFFICIAL_GALLERY,
        ) {
            inspections += 1
            testInspection()
        }
        FujifilmGalleryStrategyDispatcher.bootstrap(
            GalleryBootstrapStrategyID.CURRENT_BASELINE,
            negotiation.inspection,
            inspect = {
                inspections += 1
                testInspection()
            },
            bootstrap = {
                bootstraps += 1
            },
        )

        assertTrue(negotiation.outcome is CameraNegotiationOutcome.Required)
        assertEquals(1, inspections)
        assertEquals(1, bootstraps)
    }

    @Test
    fun baselineBootstrapPreservesLegacyInspectThenBootstrapSequence() = runTest {
        val calls = mutableListOf<String>()

        FujifilmGalleryStrategyDispatcher.bootstrap(
            GalleryBootstrapStrategyID.CURRENT_BASELINE,
            inspection = null,
            inspect = {
                calls += "inspect"
                testInspection()
            },
            bootstrap = { calls += "bootstrap" },
        )

        assertEquals(listOf("inspect", "bootstrap"), calls)
    }

    @Test
    fun notRequiredBootstrapMakesZeroWireCallsAndUnknownStrategiesFailTyped() = runTest {
        var wireCalls = 0
        FujifilmGalleryStrategyDispatcher.bootstrap(
            GalleryBootstrapStrategyID.NOT_REQUIRED_CURRENT_BASELINE,
            inspection = null,
            inspect = {
                wireCalls += 1
                testInspection()
            },
            bootstrap = { wireCalls += 1 },
        )
        assertEquals(0, wireCalls)

        listOf(
            SessionNegotiationStrategyID.UNSUPPORTED,
            SessionNegotiationStrategyID("unknown-negotiation"),
        ).forEach { strategy ->
            val failure = runCatching {
                FujifilmGalleryStrategyDispatcher.inspect(strategy) {
                    wireCalls += 1
                    testInspection()
                }
            }.exceptionOrNull()
            assertTrue(failure is FujifilmProtocolStrategyException)
        }
        listOf(
            GalleryBootstrapStrategyID.UNSUPPORTED,
            GalleryBootstrapStrategyID("unknown-bootstrap"),
        ).forEach { strategy ->
            val failure = runCatching {
                FujifilmGalleryStrategyDispatcher.bootstrap(
                    strategy,
                    inspection = null,
                    inspect = {
                        wireCalls += 1
                        testInspection()
                    },
                    bootstrap = { wireCalls += 1 },
                )
            }.exceptionOrNull()
            assertTrue(failure is FujifilmProtocolStrategyException)
        }
        assertEquals(0, wireCalls)
    }

    @Test
    fun productionCleanupClosesPreparedMediaOwnerExactlyOnceForFailureAndNormalClose() = runTest {
        listOf("prepare failed", "normal close").forEach { reason ->
            val closes = mutableListOf<String>()
            val resources = listOf(
                ClosableResource("gallery-logical", "media-owner") { closes += "$reason:gallery" },
                ClosableResource("ptp-session", "ptp-owner") { closes += "$reason:session" },
                ClosableResource("ptp-transport", "ptp-owner") { closes += "$reason:transport" },
            )

            FujifilmProductionResourceCleanup.cleanup(resources, reason)

            assertEquals(listOf("$reason:gallery", "$reason:session"), closes)
        }
    }

    @Test
    fun productionCleanupContinuesAfterOneOwnerFailsWithoutLeakingLaterOwners() = runTest {
        val closes = mutableListOf<String>()
        val failure = runCatching {
            FujifilmProductionResourceCleanup.cleanup(
                listOf(
                    ClosableResource("gallery", "media-owner") {
                        closes += "gallery"
                        error("gallery close failed")
                    },
                    ClosableResource("wifi", "wifi-owner") { closes += "wifi" },
                ),
                "prepare failed",
            )
        }.exceptionOrNull()

        assertEquals(listOf("gallery", "wifi"), closes)
        assertEquals("gallery close failed", failure?.message)
    }

    @Test
    fun productionFactoryIsBackedByConcreteBleWifiAndPtpAdapters() {
        val parameterTypes = FujifilmProductionProtocolPrimitiveFactory::class.java.constructors
            .single()
            .parameterTypes
            .map { it.simpleName }

        assertTrue(parameterTypes.contains("CameraVendorBleScanner"))
        assertTrue(parameterTypes.contains("CameraVendorBleHandshake"))
        assertTrue(parameterTypes.contains("WifiConnector"))
        assertTrue(parameterTypes.contains("PtpConnection"))
        assertTrue(parameterTypes.count { it.startsWith("Function") } >= 3)
    }
    @Test
    fun concreteBackendDelegatesEveryStageToExactlyOneWirePrimitiveWithoutCatalog() = runTest {
        val calls = mutableListOf<String>()
        val cleanupBatches = mutableListOf<List<String>>()
        val attempt = testAttempt()
        val engine = DefaultFujifilmProtocolEngine(
            PrimitiveFujifilmProtocolEngineBackend(
                primitivePorts(calls, cleanupBatches),
            ),
        )

        val discovered = engine.discover(attempt)
        val resolved = engine.resolveIdentity(discovered, attempt)
        val ble = engine.reconnectOrPair(resolved, attempt)
        val authorization = engine.authorizeTransfer(ble, attempt)
        val accessPoint = engine.activateWirelessGallery(authorization, attempt)
        val wifi = engine.joinCameraWifi(accessPoint, attempt)
        val transport = engine.openPtpTransport(wifi, attempt)
        val initialized = engine.initializePtp(transport, attempt)
        val session = engine.openCameraSession(initialized, attempt)
        val function = engine.inspectGalleryFunction(session, attempt)
        engine.prepareGallerySession(function, attempt)
        engine.cleanup(attempt.resources().asReversed(), "complete")

        assertEquals(
            listOf(
                "discover", "resolveIdentity", "reconnectOrPair", "authorizeTransfer",
                "activateWirelessGallery", "joinCameraWifi", "openPtpTransport",
                "initializePtp", "openCameraSession", "inspectGalleryFunction",
                "prepareGallerySession", "cleanup",
            ),
            calls,
        )
        assertEquals(1, calls.groupingBy { it }.eachCount().values.maxOrNull())
        assertEquals(
            listOf("gallery", "ptp-session", "ptp-transport", "wifi", "ble"),
            cleanupBatches.single(),
        )
        assertFalse(
            PrimitiveFujifilmProtocolEngineBackend::class.java.declaredMethods.any {
                it.name.contains("catalog", ignoreCase = true) || it.name.contains("loadGallery", ignoreCase = true)
            },
        )
    }

    @Test
    fun concreteBackendRegistersCallbackResourceBeforePropagatingSingleAttemptFailure() = runTest {
        val calls = mutableListOf<String>()
        val partial = Resource("callback-ble")
        val ports = primitivePorts(calls).copy(
            reconnectOrPair = { _, _, acquired ->
                calls += "reconnectOrPair"
                acquired(partial)
                error("gatt callback failed")
            },
        )
        val backend = PrimitiveFujifilmProtocolEngineBackend(ports)
        val attempt = testAttempt()

        val failure = runCatching {
            backend.reconnectOrPair(Handle("resolved"), attempt)
        }.exceptionOrNull()

        assertEquals("gatt callback failed", failure?.message)
        assertEquals(listOf("reconnectOrPair"), calls)
        assertEquals(listOf("callback-ble"), attempt.resources().map { it.resourceID })
    }

    @Test
    fun productionWireResourcesAreRegisteredBeforeTheirPrimitiveCanFail() {
        val productionSource = java.io.File(
            "src/main/java/com/camtransfer/runtime/connection/FujifilmProtocolEngine.kt",
        ).readText()

        val bleResourceAcquired = productionSource.indexOf("val resource = BleHandshakeResource(handshake, attempt.fence())\n            acquired(resource)")
        val pairingAttempted = productionSource.indexOf("FujifilmBleStrategyDispatcher.pairing", bleResourceAcquired)
        assertTrue(bleResourceAcquired >= 0)
        assertTrue(pairingAttempted > bleResourceAcquired)
        assertTrue(
            productionSource.indexOf("acquired(resource)\n            lateinit var network: Network") >= 0,
        )
        val ptpResourceAcquired = productionSource.indexOf(
            "val resource = PtpTransportResource(ptpConnection, attempt.fence())\n            acquired(resource)",
        )
        val ptpOpenAttempted = productionSource.indexOf("ptpConnection.openTransportOnce(", ptpResourceAcquired)
        assertTrue(ptpResourceAcquired >= 0)
        assertTrue(ptpOpenAttempted > ptpResourceAcquired)
        assertTrue(
            productionSource.indexOf("acquired(resource)\n            val response = connection.openSessionOnce") >= 0,
        )
        assertFalse(productionSource.contains("sessionID = response.transactionId"))
        assertTrue(productionSource.contains("sessionID = response.sessionNumber.toUInt().toString()"))
        assertTrue(
            productionSource.contains(
                "mediaSession(\n                attempt.expectedIdentity,\n                inspected.connection,\n                attempt.plan.initialCatalogStrategy,\n                acquired,\n            )",
            ),
        )
        assertTrue(
            productionSource.contains("ptpConnection.reopenTransportForInitRetry()"),
        )
        assertFalse(productionSource.contains("socketBoundToTargetNetwork = true"))
        assertTrue(productionSource.contains("socketEvidence.socketBoundToTargetNetwork"))
        assertTrue(productionSource.contains("ptpConnection.reopenTransportForInitRetry()\n                    openVerifiedSocket()"))
        assertTrue(productionSource.contains("socketFactory = wifi.network.socketFactory"))
        assertFalse(productionSource.contains("PTP socket route localIp="))
    }

    @Test
    fun productionAdapterMapsRealBackendResultsToTypedEvidenceWithoutCatalog() = runTest {
        val backend = RecordingBackend()
        val engine = DefaultFujifilmProtocolEngine(backend)
        val attempt = testAttempt()

        val discovered = engine.discover(attempt)
        val resolved = engine.resolveIdentity(discovered, attempt)
        val ble = engine.reconnectOrPair(resolved, attempt)
        val authorization = engine.authorizeTransfer(ble, attempt)
        val accessPoint = engine.activateWirelessGallery(authorization, attempt)
        val wifi = engine.joinCameraWifi(accessPoint, attempt)
        val transport = engine.openPtpTransport(wifi, attempt)
        val initialized = engine.initializePtp(transport, attempt)
        val session = engine.openCameraSession(initialized, attempt)
        val function = engine.inspectGalleryFunction(session, attempt)
        val prepared = engine.prepareGallerySession(function, attempt)

        assertEquals(
            listOf(
                "discover", "resolveIdentity", "reconnectOrPair", "authorizeTransfer",
                "activateWirelessGallery", "joinCameraWifi", "openPtpTransport",
                "initializePtp", "openCameraSession", "inspectGalleryFunction",
                "prepareGallerySession",
            ),
            backend.calls,
        )
        assertEquals(0, backend.catalogCalls)
        assertEquals(attempt.fence(), prepared.fence)
        assertSame(NoCatalogOperations, prepared.operations)
        assertEquals(
            listOf("ble", "wifi", "ptp-transport", "ptp-session", "gallery"),
            attempt.resources().map { it.resourceID },
        )
        val auth = authorization.evidence.authorization as CameraTransferAuthorizationEvidence.CredentialReference
        assertEquals("ble-gatt", auth.source)
        assertEquals("sha256:${"a".repeat(64)}", auth.referenceDigest)
        assertFalse(auth.toString().contains("camera-secret"))
        assertEquals("CAMERA-SSID", wifi.evidence.ssid)
        assertEquals("bssid-digest", wifi.evidence.bssid)
        assertEquals("192.168.0.138", wifi.evidence.routeAddress)
        assertFalse(wifi.evidence.network.socketBoundToTargetNetwork)
        assertTrue(transport.evidence.network.socketBoundToTargetNetwork)
        assertEquals(setOf(CameraVendorBleProfile.MODERN_SECURE_ADVERT), ble.evidence.advertisedServices)
        assertEquals(CameraCompatibilityFamily.RED, ble.evidence.compatibilityFamily)
        assertEquals("X-CAMERA", ble.evidence.modelName)
        assertEquals("1.23", ble.evidence.firmwareVersion)
        assertEquals(attempt.plan.ptpInitStrategy, initialized.evidence.strategy)
        assertEquals(CameraPtpTransport.CAMERA_VENDOR_LEGACY, initialized.evidence.transport)
        assertTrue(function.evidence.outcome is CameraNegotiationOutcome.Required)
    }

    @Test
    fun socketFromDifferentNetworkFailsBeforeInitAndRetainsCleanup() = runTest {
        val backend = RecordingBackend(socketNetwork = "stale")
        val engine = DefaultFujifilmProtocolEngine(backend)
        val attempt = testAttempt()
        val resolved = engine.resolveIdentity(engine.discover(attempt), attempt)
        val ble = engine.reconnectOrPair(resolved, attempt)
        val authorization = engine.authorizeTransfer(ble, attempt)
        val wifi = engine.joinCameraWifi(engine.activateWirelessGallery(authorization, attempt), attempt)
        assertTrue(runCatching { engine.openPtpTransport(wifi, attempt) }.isFailure)
        assertEquals("ptp-transport", attempt.resources().last().resourceID)
        assertFalse("initializePtp" in backend.calls)
    }

    @Test
    fun everyEngineMethodMakesExactlyOneBackendAttemptAndCleanupPreservesRequestedOrder() = runTest {
        val backend = RecordingBackend(failAt = "initializePtp")
        val engine = DefaultFujifilmProtocolEngine(backend)
        val attempt = testAttempt()
        val discovered = engine.discover(attempt)
        val resolved = engine.resolveIdentity(discovered, attempt)
        val ble = engine.reconnectOrPair(resolved, attempt)
        val authorization = engine.authorizeTransfer(ble, attempt)
        val accessPoint = engine.activateWirelessGallery(authorization, attempt)
        val wifi = engine.joinCameraWifi(accessPoint, attempt)
        val transport = engine.openPtpTransport(wifi, attempt)

        runCatching { engine.initializePtp(transport, attempt) }
        engine.cleanup(attempt.resources().asReversed(), "failed")

        assertEquals(1, backend.calls.count { it == "initializePtp" })
        assertEquals(
            listOf("ptp-transport", "wifi", "ble"),
            backend.cleanupBatches.single(),
        )
    }

    private fun testAttempt(): FujifilmConnectionAttempt {
        val identity = CameraSessionIdentity(
            UUID.fromString("00000000-0000-0000-0000-000000000444"),
            "camera-a",
            CameraTransportKind.WIFI_PTP,
            4,
        )
        val strategies = CameraConnectionStrategies.baseline(emptySet())
        val plan = CameraConnectionPlan(
            id = CameraConnectionPlanID("test-plan"),
            revision = 1,
            registryVersion = 1,
            supportStatus = CameraSupportStatus.VERIFIED,
            pairingStrategy = strategies.pairing,
            activationStrategy = strategies.activation,
            ptpInitStrategy = strategies.ptpInit,
            negotiationStrategy = strategies.negotiation,
            galleryBootstrapStrategy = strategies.galleryBootstrap,
            initialCatalogStrategy = strategies.initialCatalog,
            retryPolicy = strategies.retryPolicy,
            requiredFacts = strategies.requiredFacts,
            matchedRuleId = "wire-rule",
        )
        return FujifilmConnectionAttempt(
            expectedIdentity = identity,
            facts = CameraCompatibilityFacts(compatibilityFamily = CameraCompatibilityFamily.RED),
            plan = plan,
        )
    }

    private fun primitivePorts(
        calls: MutableList<String>,
        cleanupBatches: MutableList<List<String>> = mutableListOf(),
    ) = FujifilmProtocolPrimitivePorts(
        discover = { _, _ ->
            calls += "discover"
            FujifilmDiscoveredEndpointResult(1, Handle("discovery"))
        },
        resolveIdentity = { _, _, _ ->
            calls += "resolveIdentity"
            FujifilmResolvedCameraResult(
                "camera-a", "endpoint-digest",
                CameraCompatibilityFamilyEvidence.Known(CameraCompatibilityFamily.RED, "gatt"),
                Handle("resolved"),
            )
        },
        reconnectOrPair = { _, _, _ ->
            calls += "reconnectOrPair"
            FujifilmBleSessionResult(
                "camera-a", "camera-a",
                CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest"),
                setOf(UUID.fromString("123d8f06-62a1-4935-9322-833c531ee225")),
                setOf(UUID.fromString("85b9163e-62d1-49ff-a6f5-054b4630d4a1")),
                Handle("ble"), Resource("ble"),
            )
        },
        authorizeTransfer = { _, _, _ ->
            calls += "authorizeTransfer"
            FujifilmTransferAuthorizationResult("ble-gatt", "sha256:${"a".repeat(64)}", Handle("authorization"))
        },
        activateWirelessGallery = { _, _, _ ->
            calls += "activateWirelessGallery"
            FujifilmCameraAccessPointResult(
                true, CameraAccessPointTransferState.READY_TO_JOIN_WIFI, Handle("access-point"),
            )
        },
        joinCameraWifi = { _, _, _ ->
            calls += "joinCameraWifi"
            FujifilmWifiBindingResult(
                "CAMERA-SSID", "bssid-digest", "network-digest", "192.168.0.138",
                true, true, Handle("wifi"), Resource("wifi"),
            )
        },
        openPtpTransport = { _, _, _ ->
            calls += "openPtpTransport"
            FujifilmPtpTransportResult(
                "192.168.0.1", 55740, "network-digest", true,
                Handle("ptp-transport"), Resource("ptp-transport"),
            )
        },
        initializePtp = { _, currentAttempt, _ ->
            calls += "initializePtp"
            FujifilmInitializedPtpResult(
                currentAttempt.plan.ptpInitStrategy,
                CameraPtpTransport.CAMERA_VENDOR_LEGACY,
                Handle("initialized"),
            )
        },
        openCameraSession = { _, _, _ ->
            calls += "openCameraSession"
            FujifilmOpenCameraSessionResult("ptp-session", Handle("session"), Resource("ptp-session"))
        },
        inspectGalleryFunction = { _, _, _ ->
            calls += "inspectGalleryFunction"
            FujifilmNegotiatedGalleryFunctionResult(
                CameraNegotiationOutcome.Required(CameraFunctionEvidence(1u, 2u, 2u)),
                Handle("function"),
            )
        },
        prepareGallerySession = { _, currentAttempt, _ ->
            calls += "prepareGallerySession"
            FujifilmPreparedGallerySessionResult(
                currentAttempt.expectedIdentity,
                CameraMediaCapabilities.wifiPtpDefaults(),
                NoCatalogOperations,
                Resource("gallery"),
            )
        },
        cleanup = { resources, _ ->
            calls += "cleanup"
            cleanupBatches += resources.map { it.resourceID }
        },
    )

    private class RecordingBackend(
        private val failAt: String? = null,
        private val socketNetwork: String = "network-digest",
    ) : FujifilmProtocolEngineBackend {
        val calls = mutableListOf<String>()
        val cleanupBatches = mutableListOf<List<String>>()
        var catalogCalls = 0

        override suspend fun discover(attempt: FujifilmConnectionAttempt) = step("discover") {
            FujifilmDiscoveredEndpointResult(endpointCount = 1, handle = Handle("discovery"))
        }

        override suspend fun resolveIdentity(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt) = step("resolveIdentity") {
            FujifilmResolvedCameraResult(
                cameraID = "camera-a",
                endpointDigest = "endpoint-digest",
                compatibilityFamily = CameraCompatibilityFamilyEvidence.Known(CameraCompatibilityFamily.RED, "gatt"),
                handle = Handle("resolved"),
            )
        }

        override suspend fun reconnectOrPair(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt) = step("reconnectOrPair") {
            FujifilmBleSessionResult(
                gattIdentity = "camera-a",
                targetRecordIdentity = "camera-a",
                persistence = CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest"),
                discoveredServices = setOf(UUID.fromString("123d8f06-62a1-4935-9322-833c531ee225")),
                discoveredCharacteristics = setOf(UUID.fromString("85b9163e-62d1-49ff-a6f5-054b4630d4a1")),
                handle = Handle("ble-handle"),
                resource = Resource("ble"),
                advertisedServices = setOf(CameraVendorBleProfile.MODERN_SECURE_ADVERT),
                compatibilityFamily = CameraCompatibilityFamily.RED,
                modelName = "X-CAMERA",
                firmwareVersion = "1.23",
            )
        }

        override suspend fun authorizeTransfer(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt) = step("authorizeTransfer") {
            FujifilmTransferAuthorizationResult(
                credentialSource = "ble-gatt",
                credentialReferenceDigest = "sha256:${"a".repeat(64)}",
                handle = Handle("authorization"),
            )
        }

        override suspend fun activateWirelessGallery(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt) = step("activateWirelessGallery") {
            FujifilmCameraAccessPointResult(
                activationAcknowledged = true,
                transferState = CameraAccessPointTransferState.READY_TO_JOIN_WIFI,
                handle = Handle("access-point"),
            )
        }

        override suspend fun joinCameraWifi(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt) = step("joinCameraWifi") {
            FujifilmWifiBindingResult(
                ssid = "CAMERA-SSID",
                bssidDigest = "bssid-digest",
                networkHandleDigest = "network-digest",
                routeAddress = "192.168.0.138",
                routeMatchesCamera = true,
                socketBoundToTargetNetwork = false,
                handle = Handle("wifi-handle"),
                resource = Resource("wifi"),
            )
        }

        override suspend fun openPtpTransport(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt) = step("openPtpTransport") {
            FujifilmPtpTransportResult(
                host = "192.168.0.1",
                port = 55740,
                networkHandleDigest = socketNetwork,
                socketBoundToTargetNetwork = true,
                handle = Handle("ptp-transport-handle"),
                resource = Resource("ptp-transport"),
            )
        }

        override suspend fun initializePtp(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt) = step("initializePtp") {
            FujifilmInitializedPtpResult(
                strategy = attempt.plan.ptpInitStrategy,
                transport = CameraPtpTransport.CAMERA_VENDOR_LEGACY,
                handle = Handle("initialized"),
            )
        }

        override suspend fun openCameraSession(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt) = step("openCameraSession") {
            FujifilmOpenCameraSessionResult(
                sessionID = "ptp-session-1",
                handle = Handle("session"),
                resource = Resource("ptp-session"),
            )
        }

        override suspend fun inspectGalleryFunction(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt) = step("inspectGalleryFunction") {
            FujifilmNegotiatedGalleryFunctionResult(
                outcome = CameraNegotiationOutcome.Required(CameraFunctionEvidence(1u, 2u, 2u)),
                handle = Handle("function"),
            )
        }

        override suspend fun prepareGallerySession(handle: FujifilmBackendHandle, attempt: FujifilmConnectionAttempt) = step("prepareGallerySession") {
            FujifilmPreparedGallerySessionResult(
                identity = attempt.expectedIdentity,
                capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
                operations = NoCatalogOperations,
                resource = Resource("gallery"),
            )
        }

        override suspend fun cleanup(resources: List<FujifilmConnectionResource>, reason: String) {
            cleanupBatches += resources.map { it.resourceID }
        }

        private fun <T> step(name: String, value: () -> T): T {
            calls += name
            if (failAt == name) error("$name failed")
            return value()
        }
    }

    private data class Resource(override val resourceID: String) : FujifilmClosableConnectionResource {
        override suspend fun close(reason: String) = Unit
    }
    private data class Handle(val value: String) : FujifilmBackendHandle

    private class ClosableResource(
        override val resourceID: String,
        override val physicalOwnerID: String,
        private val onClose: suspend () -> Unit,
    ) : FujifilmClosableConnectionResource {
        override suspend fun close(reason: String) = onClose()
    }

    private fun testInspection() = com.camtransfer.protocol.CameraVendorFunctionInspection(
        functionMode = 1u,
        firstFunctionVersion = 2u,
        cameraFunctionVersion = 2u,
        selectedFunctionVersion = 2u,
    )

    private fun pairedRecord(
        cameraID: String,
        deviceName: String,
        bluetoothAddress: String?,
    ) = CameraVendorPairedCameraRecord(
        deviceName = deviceName,
        serialNumber = "",
        wifiConfigurations = emptyList(),
        bluetoothAddress = bluetoothAddress,
        cameraId = cameraID,
    )
}

private object NoCatalogOperations : CameraTransportOperations {
    override suspend fun queryCatalog(context: CameraCommandContext, query: CameraCatalogQuery): CameraCatalogSnapshot =
        error("Catalog is Runtime-owned")
    override suspend fun readObjectInfo(context: CameraCommandContext, media: CameraMediaReference): CameraObjectDetails = error("unused")
    override suspend fun readThumbnail(context: CameraCommandContext, media: CameraMediaReference): ByteArray = error("unused")
    override suspend fun readPreview(context: CameraCommandContext, media: CameraMediaReference): ByteArray = error("unused")
    override suspend fun writeOriginal(context: CameraCommandContext, media: CameraMediaReference, sink: CameraDownloadSink): Long = error("unused")
    override suspend fun writeCompressed(context: CameraCommandContext, media: CameraMediaReference, sink: CameraDownloadSink): Long = error("unused")
    override suspend fun drainCancelledCommand(context: CameraCommandContext): PhysicalCleanupOutcome = PhysicalCleanupOutcome.DRAINED
    override suspend fun close(reason: String): PhysicalCleanupOutcome = PhysicalCleanupOutcome.CLOSED
}

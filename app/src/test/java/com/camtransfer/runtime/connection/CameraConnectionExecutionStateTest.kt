package com.camtransfer.runtime.connection

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraConnectionExecutionStateTest {
    private val service = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val characteristic = UUID.fromString("00000000-0000-0000-0000-000000000002")
    private val plan = verifiedPlan()

    @Test
    fun completeRequiresStrictCurrentBarrierOrderAndAcceptsFullPrefix() {
        val state = newState()

        assertThrows(IllegalArgumentException::class.java) {
            state.complete(CameraConnectionBarrier.IDENTITY_RESOLVED, evidence(state, CameraConnectionBarrier.IDENTITY_RESOLVED))
        }
        completeThrough(state, CameraConnectionBarrier.PREPARED_CAMERA_SESSION)

        assertEquals(CameraConnectionBarrier.entries.toSet(), state.completedBarriers)
        assertEquals(null, state.currentBarrier)
    }

    @Test
    fun firstFailureMakesStateTerminalAndCleanupCannotReplaceIt() {
        val state = newState()
        completeThrough(state, CameraConnectionBarrier.IDENTITY_RESOLVED)
        val primary = CameraConnectionFailure(
            CameraConnectionFailureKind.PAIRING_REJECTED,
            CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
            "camera rejected pairing",
        )
        state.recordFailure(primary)
        state.recordFailure(
            CameraConnectionFailure(
                CameraConnectionFailureKind.CLEANUP_INCOMPLETE,
                CameraConnectionBarrier.IDENTITY_RESOLVED,
                "cleanup incomplete",
            ),
        )

        assertEquals(primary, state.firstFailure)
        assertThrows(IllegalStateException::class.java) {
            state.complete(
                CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
                evidence(state, CameraConnectionBarrier.PAIRED_OR_RECONNECTED),
            )
        }
        assertThrows(IllegalStateException::class.java) {
            state.revisePlan(revisedPlan(state.plan, CameraPlanRevisionCheckpoint.GATT_DISCOVERY), gattFacts())
        }
    }

    @Test
    fun gattCheckpointAtomicallyMergesFactsWithPlanRevision() {
        val state = newState(CameraCompatibilityFacts(compatibilityFamily = CameraCompatibilityFamily.RED))
        completeThrough(state, CameraConnectionBarrier.PAIRED_OR_RECONNECTED)
        val revised = revisedPlan(state.plan, CameraPlanRevisionCheckpoint.GATT_DISCOVERY)

        state.revisePlan(revised, gattFacts())

        assertEquals(2, state.plan.revision)
        assertEquals(emptySet<UUID>(), state.facts.advertisedServices)
        assertEquals(setOf(service), state.facts.discoveredServices)
        assertEquals(setOf(characteristic), state.facts.discoveredCharacteristics)
        assertEquals(CameraCompatibilityFamily.RED, state.facts.compatibilityFamily)
        assertEquals(CameraPlanRevisionCheckpoint.GATT_DISCOVERY, state.revisionHistory.single().checkpoint)
    }

    @Test
    fun ptpAndFunctionCheckpointFactsAreObservableAndCannotRegress() {
        val state = newState(gattFacts())
        completeThrough(state, CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED)
        val initEvidence = CameraPtpInitEvidence(plan.ptpInitStrategy, CameraPtpTransport.CAMERA_VENDOR_LEGACY)
        state.revisePlan(
            revisedPlan(state.plan, CameraPlanRevisionCheckpoint.PTP_INIT),
            gattFacts(successfulInit = initEvidence, transport = CameraPtpTransport.CAMERA_VENDOR_LEGACY),
        )
        completeThrough(state, CameraConnectionBarrier.FUNCTION_NEGOTIATED)
        val function = CameraFunctionEvidence(1u, 2u, 2u)
        state.revisePlan(
            revisedPlan(state.plan, CameraPlanRevisionCheckpoint.FUNCTION_NEGOTIATION),
            gattFacts(
                successfulInit = initEvidence,
                transport = CameraPtpTransport.CAMERA_VENDOR_LEGACY,
                function = function,
            ),
        )

        assertEquals(initEvidence, state.facts.successfulInit)
        assertEquals(CameraPtpTransport.CAMERA_VENDOR_LEGACY, state.facts.operationTransport)
        assertEquals(function, state.facts.functionEvidence)
        val currentPlan = state.plan
        assertThrows(IllegalArgumentException::class.java) {
            state.revisePlan(
                revisedPlan(currentPlan, CameraPlanRevisionCheckpoint.FUNCTION_NEGOTIATION),
                gattFacts(
                    successfulInit = CameraPtpInitEvidence(
                        PtpInitStrategyID("older-init"),
                        CameraPtpTransport.STANDARD_PTP_IP,
                    ),
                    transport = CameraPtpTransport.STANDARD_PTP_IP,
                    function = CameraFunctionEvidence(0u, 1u, 1u),
                ),
            )
        }
        assertEquals(currentPlan, state.plan)
        assertEquals(function, state.facts.functionEvidence)
    }

    @Test
    fun planRevisionPreservesRegistryVersionAndCompletedStrategies() {
        val state = newState(gattFacts())
        completeThrough(state, CameraConnectionBarrier.PAIRED_OR_RECONNECTED)

        assertThrows(IllegalArgumentException::class.java) {
            state.revisePlan(
                revisedPlan(state.plan, CameraPlanRevisionCheckpoint.GATT_DISCOVERY).copy(registryVersion = 2),
                gattFacts(),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            state.revisePlan(
                revisedPlan(state.plan, CameraPlanRevisionCheckpoint.GATT_DISCOVERY).copy(
                    pairingStrategy = PairingStrategyID("changed"),
                ),
                gattFacts(),
            )
        }
    }

    @Test
    fun planConstructorEnforcesSupportAndUnsupportedStrategyInvariants() {
        assertThrows(IllegalArgumentException::class.java) { verifiedPlan(matchedRuleId = null) }
        assertThrows(IllegalArgumentException::class.java) {
            verifiedPlan().copy(pairingStrategy = PairingStrategyID.UNSUPPORTED)
        }
        assertThrows(IllegalArgumentException::class.java) {
            verifiedPlan().copy(retryPolicy = CameraConnectionRetryPolicy.UNSUPPORTED)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CameraConnectionPlan.unsupported(1).copy(pairingStrategy = PairingStrategyID("unsafe"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CameraConnectionPlan.unsupported(1).copy(retryPolicy = CameraConnectionRetryPolicy.DEFAULT)
        }
        assertEquals(CameraConnectionStrategies.unsupported(), CameraConnectionPlan.unsupported(1).strategies())
    }

    @Test
    fun pairingPersistenceHasStableValueSemantics() {
        assertEquals(
            CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest"),
            CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest"),
        )
        assertEquals(
            CameraPairingPersistenceEvidence.FirstPairingPersisted("record-digest"),
            CameraPairingPersistenceEvidence.FirstPairingPersisted("record-digest"),
        )
        assertFalse(
            CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest") ==
                CameraPairingPersistenceEvidence.FirstPairingPersisted("record-digest"),
        )
    }

    @Test
    fun typedEvidenceRejectsUnsafeOrIncompleteValues() {
        assertThrows(IllegalArgumentException::class.java) {
            CameraConnectionEvidence.TransferAuthorized(
                1,
                "rule",
                CameraTransferAuthorizationEvidence.CredentialReference("ble", "plain-secret"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            CameraConnectionEvidence.PtpTransportConnected(
                1,
                "rule",
                "192.168.0.1",
                70_000,
                CameraTargetNetworkEvidence("network-digest", true),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            CameraConnectionEvidence.IdentityResolved(
                1,
                "rule",
                " ",
                CameraBleEndpointEvidence("endpoint-digest"),
                CameraCompatibilityFamilyEvidence.ExplicitUnknown("not observed"),
            )
        }
    }

    @Test
    fun failureTaxonomyRetainsAllSpecifiedConnectionBoundaries() {
        assertTrue(
            CameraConnectionFailureKind.entries.toSet().containsAll(
                setOf(
                    CameraConnectionFailureKind.UNSUPPORTED_COMPATIBILITY,
                    CameraConnectionFailureKind.IDENTITY_MISMATCH,
                    CameraConnectionFailureKind.PAIRING_REJECTED,
                    CameraConnectionFailureKind.TRANSFER_AUTHORIZATION_MISSING,
                    CameraConnectionFailureKind.CAMERA_ACCESS_POINT_TIMEOUT,
                    CameraConnectionFailureKind.WIFI_BINDING_FAILED,
                    CameraConnectionFailureKind.PTP_TRANSPORT_FAILED,
                    CameraConnectionFailureKind.PTP_INIT_REJECTED,
                    CameraConnectionFailureKind.SESSION_NEGOTIATION_FAILED,
                    CameraConnectionFailureKind.GALLERY_BOOTSTRAP_FAILED,
                    CameraConnectionFailureKind.CATALOG_VALIDATION_FAILED,
                    CameraConnectionFailureKind.TRANSPORT_LOST,
                    CameraConnectionFailureKind.CANCELLED,
                    CameraConnectionFailureKind.CLEANUP_INCOMPLETE,
                ),
            ),
        )
    }

    @Test
    fun pairedEvidenceSnapshotsGattFactsAndRequiresIdentityMatch() {
        val services = mutableSetOf(service)
        val characteristics = mutableSetOf(characteristic)
        val paired = CameraConnectionEvidence.PairedOrReconnected(
            1,
            "rule",
            "camera-a",
            "camera-a",
            CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest"),
            services,
            characteristics,
        )
        services.clear()
        characteristics.clear()

        assertEquals(setOf(service), paired.discoveredServices)
        assertEquals(setOf(characteristic), paired.discoveredCharacteristics)
        assertEquals(
            paired,
            CameraConnectionEvidence.PairedOrReconnected(
                1,
                "rule",
                "camera-a",
                "camera-a",
                CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest"),
                setOf(service),
                setOf(characteristic),
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            CameraConnectionEvidence.PairedOrReconnected(
                1,
                "rule",
                "camera-a",
                "camera-b",
                CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest"),
                setOf(service),
                setOf(characteristic),
            )
        }
    }

    private fun newState(facts: CameraCompatibilityFacts = CameraCompatibilityFacts()) =
        CameraConnectionExecutionState.new(UUID.randomUUID(), 1, facts, plan)

    private fun completeThrough(state: CameraConnectionExecutionState, target: CameraConnectionBarrier) {
        while (state.currentBarrier != null) {
            val barrier = state.currentBarrier ?: return
            state.complete(barrier, evidence(state, barrier))
            if (barrier == target) return
        }
    }

    private fun evidence(state: CameraConnectionExecutionState, barrier: CameraConnectionBarrier): CameraConnectionEvidence {
        val revision = state.plan.revision
        return when (barrier) {
            CameraConnectionBarrier.DISCOVERING -> CameraConnectionEvidence.DiscoveryCompleted(revision, "rule", 1)
            CameraConnectionBarrier.IDENTITY_RESOLVED -> CameraConnectionEvidence.IdentityResolved(
                revision,
                "rule",
                "camera-a",
                CameraBleEndpointEvidence("endpoint-digest"),
                CameraCompatibilityFamilyEvidence.Known(CameraCompatibilityFamily.RED, "service"),
            )
            CameraConnectionBarrier.PAIRED_OR_RECONNECTED -> CameraConnectionEvidence.PairedOrReconnected(
                revision,
                "rule",
                "camera-a",
                "camera-a",
                CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest"),
                setOf(service),
                setOf(characteristic),
            )
            CameraConnectionBarrier.TRANSFER_AUTHORIZED -> CameraConnectionEvidence.TransferAuthorized(
                revision,
                "rule",
                CameraTransferAuthorizationEvidence.EquivalentAuthorization("verified-record"),
            )
            CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY -> CameraConnectionEvidence.CameraAccessPointReady(
                revision,
                "rule",
                true,
                CameraAccessPointTransferState.READY_TO_JOIN_WIFI,
            )
            CameraConnectionBarrier.WIFI_BOUND -> CameraConnectionEvidence.WifiBound(
                revision,
                "rule",
                "FUJIFILM-X-T5",
                "bssid-digest",
                CameraTargetNetworkEvidence("network-digest", true),
                "192.168.0.2",
                true,
            )
            CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED -> CameraConnectionEvidence.PtpTransportConnected(
                revision,
                "rule",
                "192.168.0.1",
                55740,
                CameraTargetNetworkEvidence("network-digest", true),
            )
            CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED -> CameraConnectionEvidence.PtpInitAcknowledged(
                revision,
                "rule",
                state.plan.ptpInitStrategy,
                CameraPtpTransport.CAMERA_VENDOR_LEGACY,
            )
            CameraConnectionBarrier.PTP_SESSION_OPENED -> CameraConnectionEvidence.PtpSessionOpened(revision, "rule", "ptp-session")
            CameraConnectionBarrier.FUNCTION_NEGOTIATED -> CameraConnectionEvidence.FunctionNegotiated(
                revision,
                "rule",
                state.plan.negotiationStrategy,
                CameraNegotiationOutcome.Required(CameraFunctionEvidence(1u, 2u, 2u)),
            )
            CameraConnectionBarrier.GALLERY_SESSION_PREPARED -> CameraConnectionEvidence.GallerySessionPrepared(
                revision,
                "rule",
                state.plan.galleryBootstrapStrategy,
            )
            CameraConnectionBarrier.PREPARED_CAMERA_SESSION -> CameraConnectionEvidence.PreparedCameraSession(
                revision,
                "rule",
                "prepared-session",
            )
        }
    }

    private fun revisedPlan(
        current: CameraConnectionPlan,
        checkpoint: CameraPlanRevisionCheckpoint,
    ) = current.copy(
        revision = current.revision + 1,
        matchedRuleId = "revision-rule-${current.revision + 1}",
        revisionCheckpoint = checkpoint,
        revisionReason = "new typed facts",
    )

    private fun gattFacts(
        successfulInit: CameraPtpInitEvidence? = null,
        transport: CameraPtpTransport? = null,
        function: CameraFunctionEvidence? = null,
    ) = CameraCompatibilityFacts(
        compatibilityFamily = CameraCompatibilityFamily.RED,
        discoveredServices = setOf(service),
        discoveredCharacteristics = setOf(characteristic),
        successfulInit = successfulInit,
        operationTransport = transport,
        functionEvidence = function,
    )

    private fun verifiedPlan(matchedRuleId: String? = "initial-rule") = CameraConnectionPlan(
        id = CameraConnectionPlanID("test-plan"),
        revision = 1,
        registryVersion = 1,
        supportStatus = CameraSupportStatus.VERIFIED,
        pairingStrategy = PairingStrategyID("pair"),
        activationStrategy = ActivationStrategyID("activate"),
        ptpInitStrategy = PtpInitStrategyID("init"),
        negotiationStrategy = SessionNegotiationStrategyID("negotiation"),
        galleryBootstrapStrategy = GalleryBootstrapStrategyID("bootstrap"),
        initialCatalogStrategy = InitialCatalogStrategyID("catalog"),
        retryPolicy = CameraConnectionRetryPolicy.DEFAULT,
        requiredFacts = emptySet(),
        matchedRuleId = matchedRuleId,
    )
}

private fun CameraConnectionPlan.strategies() = CameraConnectionStrategies(
    pairingStrategy,
    activationStrategy,
    ptpInitStrategy,
    negotiationStrategy,
    galleryBootstrapStrategy,
    initialCatalogStrategy,
    retryPolicy,
    requiredFacts,
    bleEndpointStrategies,
)

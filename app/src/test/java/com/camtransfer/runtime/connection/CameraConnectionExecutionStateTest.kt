package com.camtransfer.runtime.connection

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraConnectionExecutionStateTest {
    private val plan = CameraConnectionPlan(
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
        matchedRuleId = "initial-rule",
    )

    @Test
    fun firstFailureCannotBeReplacedByCleanupFailure() {
        val state = CameraConnectionExecutionState.new(UUID.randomUUID(), 1, CameraCompatibilityFacts(), plan)
        val primary = CameraConnectionFailure(
            kind = CameraConnectionFailureKind.PTP_INIT_REJECTED,
            barrier = CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
            detail = "missing ack",
        )
        val cleanup = CameraConnectionFailure(
            kind = CameraConnectionFailureKind.CLEANUP_INCOMPLETE,
            barrier = CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED,
            detail = "cleanup failed",
        )

        state.recordFailure(primary)
        state.recordFailure(cleanup)

        assertEquals(primary, state.firstFailure)
    }

    @Test
    fun notRequiredEvidenceCarriesPlanRevisionAndRuleId() {
        val state = CameraConnectionExecutionState.new(UUID.randomUUID(), 1, CameraCompatibilityFacts(), plan)
        val evidence = CameraConnectionEvidence.FunctionNegotiated(
            planRevision = plan.revision,
            ruleId = "baseline-not-required",
            strategy = plan.negotiationStrategy,
            outcome = CameraNegotiationOutcome.NotRequired("verified baseline does not negotiate"),
        )

        state.complete(CameraConnectionBarrier.FUNCTION_NEGOTIATED, evidence)

        assertTrue(state.completedBarriers.contains(CameraConnectionBarrier.FUNCTION_NEGOTIATED))
        assertEquals(evidence, state.evidence[CameraConnectionBarrier.FUNCTION_NEGOTIATED])
    }

    @Test
    fun completeRejectsEvidenceForAnotherBarrier() {
        val state = CameraConnectionExecutionState.new(UUID.randomUUID(), 1, CameraCompatibilityFacts(), plan)

        assertThrows(IllegalArgumentException::class.java) {
            state.complete(
                CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
                CameraConnectionEvidence.IdentityResolved(
                    plan.revision,
                    "identity-rule",
                    "camera-a",
                    CameraBleEndpointEvidence("endpoint-digest"),
                    CameraCompatibilityFamilyEvidence.Known(CameraCompatibilityFamily.RED, "advertised-service"),
                ),
            )
        }
    }

    @Test
    fun typedEvidenceRequiresSafeCompleteConnectionFacts() {
        assertThrows(IllegalArgumentException::class.java) {
            CameraConnectionEvidence.IdentityResolved(
                plan.revision,
                "identity-rule",
                " ",
                CameraBleEndpointEvidence("endpoint-digest"),
                CameraCompatibilityFamilyEvidence.ExplicitUnknown("no verified family evidence"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            CameraConnectionEvidence.TransferAuthorized(
                plan.revision,
                "authorization-rule",
                CameraTransferAuthorizationEvidence.CredentialReference("ble", "secret-password"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            CameraConnectionEvidence.PtpTransportConnected(
                plan.revision,
                "transport-rule",
                "192.168.0.1",
                70_000,
                CameraTargetNetworkEvidence("network-digest", socketBoundToTargetNetwork = true),
            )
        }
        assertThrows(IllegalArgumentException::class.java) { PtpInitStrategyID(" ") }
        assertThrows(IllegalArgumentException::class.java) { SessionNegotiationStrategyID("") }
        assertThrows(IllegalArgumentException::class.java) { GalleryBootstrapStrategyID(" ") }

        val wifi = CameraConnectionEvidence.WifiBound(
            plan.revision,
            "wifi-rule",
            ssid = "FUJIFILM-X-T5",
            bssid = "bssid-digest",
            network = CameraTargetNetworkEvidence("network-digest", socketBoundToTargetNetwork = true),
            routeAddress = "192.168.0.2",
            routeMatchesCamera = true,
        )
        assertEquals("network-digest", wifi.network.networkHandleDigest)
    }

    @Test
    fun failureTaxonomyCoversConnectionAndCleanupBoundaries() {
        assertEquals(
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
                CameraConnectionFailureKind.TIMEOUT,
                CameraConnectionFailureKind.CANCELLED,
                CameraConnectionFailureKind.STALE_GENERATION,
                CameraConnectionFailureKind.CLEANUP_INCOMPLETE,
            ),
            CameraConnectionFailureKind.entries.toSet(),
        )
    }

    @Test
    fun planRevisionDoesNotReplayCompletedBarriersAndRecordsReason() {
        val state = CameraConnectionExecutionState.new(UUID.randomUUID(), 1, CameraCompatibilityFacts(), plan)
        state.complete(
            CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
            pairedEvidence(),
        )
        val revised = plan.copy(
            revision = 2,
            matchedRuleId = "stricter-rule",
            revisionCheckpoint = CameraPlanRevisionCheckpoint.GATT_DISCOVERY,
            revisionReason = "GATT discovery selected a stricter activation rule",
        )

        state.revisePlan(revised)

        assertTrue(state.completedBarriers.contains(CameraConnectionBarrier.PAIRED_OR_RECONNECTED))
        assertEquals(2, state.plan.revision)
        assertEquals("GATT discovery selected a stricter activation rule", state.plan.revisionReason)
        assertFalse(state.shouldReplay(CameraConnectionBarrier.PAIRED_OR_RECONNECTED))
        assertTrue(state.shouldReplay(CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED))
        assertThrows(IllegalArgumentException::class.java) {
            state.complete(
                CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
                pairedEvidence(planRevision = 2, ruleId = "stricter-rule"),
            )
        }
    }

    @Test
    fun gattRevisionRequiresDiscoveredUuidFactsInPairedEvidence() {
        assertThrows(IllegalArgumentException::class.java) {
            CameraConnectionEvidence.PairedOrReconnected(
                planRevision = plan.revision,
                ruleId = "pair-rule",
                gattIdentity = "camera-a",
                targetRecordIdentity = "camera-a",
                persistence = CameraPairingPersistenceEvidence.FirstPairingPersisted("record-digest"),
                discoveredServices = emptySet(),
                discoveredCharacteristics = emptySet(),
            )
        }
    }

    @Test
    fun pairedEvidenceSnapshotsGattUuidFacts() {
        val service = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val characteristic = UUID.fromString("00000000-0000-0000-0000-000000000002")
        val services = mutableSetOf(service)
        val characteristics = mutableSetOf(characteristic)
        val evidence = CameraConnectionEvidence.PairedOrReconnected(
            planRevision = plan.revision,
            ruleId = "pair-rule",
            gattIdentity = "camera-a",
            targetRecordIdentity = "camera-a",
            persistence = CameraPairingPersistenceEvidence.FirstPairingPersisted("record-digest"),
            discoveredServices = services,
            discoveredCharacteristics = characteristics,
        )

        services.clear()
        characteristics.clear()

        assertEquals(setOf(service), evidence.discoveredServices)
        assertEquals(setOf(characteristic), evidence.discoveredCharacteristics)
    }

    @Test
    fun pairingPersistenceDistinguishesRememberedReconnectFromFirstPairing() {
        val remembered = pairedEvidence(
            persistence = CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest"),
        )
        val firstPairing = pairedEvidence(
            persistence = CameraPairingPersistenceEvidence.FirstPairingPersisted("record-digest"),
        )

        assertTrue(remembered.persistence is CameraPairingPersistenceEvidence.RememberedRecordVerified)
        assertTrue(firstPairing.persistence is CameraPairingPersistenceEvidence.FirstPairingPersisted)
        assertThrows(IllegalArgumentException::class.java) {
            CameraPairingPersistenceEvidence.FirstPairingPersisted(" ")
        }
    }

    @Test
    fun planRevisionCannotChangeStrategiesForCompletedBarriers() {
        data class CompletedStrategy(
            val completions: List<Pair<CameraConnectionBarrier, CameraConnectionEvidence>>,
            val mutate: (CameraConnectionPlan) -> CameraConnectionPlan,
            val checkpoint: CameraPlanRevisionCheckpoint,
        )
        val cases = listOf(
            CompletedStrategy(
                listOf(CameraConnectionBarrier.PAIRED_OR_RECONNECTED to pairedEvidence()),
                { it.copy(pairingStrategy = PairingStrategyID("changed")) },
                CameraPlanRevisionCheckpoint.GATT_DISCOVERY,
            ),
            CompletedStrategy(
                listOf(
                    CameraConnectionBarrier.PAIRED_OR_RECONNECTED to pairedEvidence(),
                    CameraConnectionBarrier.CAMERA_ACCESS_POINT_READY to
                        CameraConnectionEvidence.CameraAccessPointReady(
                            plan.revision,
                            "activation-rule",
                            activationAcknowledged = true,
                            state = CameraAccessPointTransferState.READY_TO_JOIN_WIFI,
                        ),
                ),
                { it.copy(activationStrategy = ActivationStrategyID("changed")) },
                CameraPlanRevisionCheckpoint.GATT_DISCOVERY,
            ),
            CompletedStrategy(
                listOf(
                    CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED to
                        CameraConnectionEvidence.PtpInitAcknowledged(
                            plan.revision,
                            "ptp-rule",
                            plan.ptpInitStrategy,
                            CameraPtpTransport.CAMERA_VENDOR_LEGACY,
                        ),
                ),
                { it.copy(ptpInitStrategy = PtpInitStrategyID("changed")) },
                CameraPlanRevisionCheckpoint.PTP_INIT,
            ),
            CompletedStrategy(
                listOf(
                    CameraConnectionBarrier.FUNCTION_NEGOTIATED to
                        CameraConnectionEvidence.FunctionNegotiated(
                            plan.revision,
                            "function-rule",
                            plan.negotiationStrategy,
                            CameraNegotiationOutcome.NotRequired("verified baseline"),
                        ),
                ),
                { it.copy(negotiationStrategy = SessionNegotiationStrategyID("changed")) },
                CameraPlanRevisionCheckpoint.FUNCTION_NEGOTIATION,
            ),
            CompletedStrategy(
                listOf(
                    CameraConnectionBarrier.FUNCTION_NEGOTIATED to
                        CameraConnectionEvidence.FunctionNegotiated(
                            plan.revision,
                            "function-rule",
                            plan.negotiationStrategy,
                            CameraNegotiationOutcome.NotRequired("verified baseline"),
                        ),
                    CameraConnectionBarrier.GALLERY_SESSION_PREPARED to
                        CameraConnectionEvidence.GallerySessionPrepared(
                            plan.revision,
                            "gallery-rule",
                            plan.galleryBootstrapStrategy,
                        ),
                ),
                { it.copy(galleryBootstrapStrategy = GalleryBootstrapStrategyID("changed")) },
                CameraPlanRevisionCheckpoint.FUNCTION_NEGOTIATION,
            ),
        )

        cases.forEach { case ->
            val state = CameraConnectionExecutionState.new(UUID.randomUUID(), 1, CameraCompatibilityFacts(), plan)
            case.completions.forEach { (barrier, evidence) -> state.complete(barrier, evidence) }
            val revised = case.mutate(plan).copy(
                revision = 2,
                matchedRuleId = "revision-rule",
                revisionCheckpoint = case.checkpoint,
                revisionReason = "new session evidence",
            )

            assertThrows(IllegalArgumentException::class.java) { state.revisePlan(revised) }
        }
    }

    @Test
    fun planRevisionRequiresCompletedTypedCheckpointEvidenceAndMatchedRule() {
        val state = CameraConnectionExecutionState.new(UUID.randomUUID(), 1, CameraCompatibilityFacts(), plan)
        val revisionWithoutCheckpointEvidence = plan.copy(
            revision = 2,
            matchedRuleId = "ptp-rule",
            revisionCheckpoint = CameraPlanRevisionCheckpoint.PTP_INIT,
            revisionReason = "valid init ack selected transport",
        )

        assertThrows(IllegalArgumentException::class.java) {
            state.revisePlan(revisionWithoutCheckpointEvidence)
        }
        assertThrows(IllegalArgumentException::class.java) {
            plan.copy(
                revision = 2,
                matchedRuleId = null,
                revisionCheckpoint = CameraPlanRevisionCheckpoint.FUNCTION_NEGOTIATION,
                revisionReason = "function response changed plan",
            )
        }
    }

    private fun pairedEvidence(
        planRevision: Int = plan.revision,
        ruleId: String = "pair-rule",
        persistence: CameraPairingPersistenceEvidence =
            CameraPairingPersistenceEvidence.RememberedRecordVerified("record-digest"),
    ) = CameraConnectionEvidence.PairedOrReconnected(
        planRevision = planRevision,
        ruleId = ruleId,
        gattIdentity = "camera-a",
        targetRecordIdentity = "camera-a",
        persistence = persistence,
        discoveredServices = setOf(UUID.fromString("00000000-0000-0000-0000-000000000001")),
        discoveredCharacteristics = setOf(UUID.fromString("00000000-0000-0000-0000-000000000002")),
    )

}

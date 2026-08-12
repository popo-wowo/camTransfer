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
            kind = CameraConnectionFailureKind.PTP_INIT,
            barrier = CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED,
            detail = "missing ack",
        )
        val cleanup = CameraConnectionFailure(
            kind = CameraConnectionFailureKind.CLEANUP,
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
                CameraConnectionEvidence.IdentityResolved(plan.revision, "identity-rule", "camera-a"),
            )
        }
    }

    @Test
    fun failureTaxonomyCoversConnectionAndCleanupBoundaries() {
        assertEquals(
            setOf(
                CameraConnectionFailureKind.UNSUPPORTED_COMPATIBILITY,
                CameraConnectionFailureKind.IDENTITY_MISMATCH,
                CameraConnectionFailureKind.PAIRING_REJECTION,
                CameraConnectionFailureKind.TRANSPORT,
                CameraConnectionFailureKind.PTP_INIT,
                CameraConnectionFailureKind.NEGOTIATION,
                CameraConnectionFailureKind.GALLERY_BOOTSTRAP,
                CameraConnectionFailureKind.TIMEOUT,
                CameraConnectionFailureKind.CANCELLED,
                CameraConnectionFailureKind.STALE_GENERATION,
                CameraConnectionFailureKind.CLEANUP,
            ),
            CameraConnectionFailureKind.entries.toSet(),
        )
    }

    @Test
    fun planRevisionDoesNotReplayCompletedBarriersAndRecordsReason() {
        val state = CameraConnectionExecutionState.new(UUID.randomUUID(), 1, CameraCompatibilityFacts(), plan)
        state.complete(
            CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
            CameraConnectionEvidence.PairedOrReconnected(plan.revision, "pair-rule", "camera-a"),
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
                CameraConnectionEvidence.PairedOrReconnected(2, "stricter-rule", "camera-a"),
            )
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
}

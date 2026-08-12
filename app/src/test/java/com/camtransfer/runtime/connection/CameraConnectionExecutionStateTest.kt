package com.camtransfer.runtime.connection

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraConnectionExecutionStateTest {
    private val plan = CameraConnectionPlan.unsupported(registryVersion = 1)

    @Test
    fun firstFailureCannotBeReplacedByCleanupFailure() {
        val state = CameraConnectionExecutionState.new(UUID.randomUUID(), 1, CameraCompatibilityFacts(), plan)
        val primary = CameraConnectionFailure(CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED, "missing ack")
        val cleanup = CameraConnectionFailure(CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED, "cleanup failed", isCleanup = true)

        state.recordFailure(primary)
        state.recordFailure(cleanup)

        assertEquals(primary, state.firstFailure)
    }

    @Test
    fun notRequiredEvidenceCarriesPlanRevisionAndRuleId() {
        val state = CameraConnectionExecutionState.new(UUID.randomUUID(), 1, CameraCompatibilityFacts(), plan)
        val evidence = CameraConnectionEvidence.NotRequired(
            planRevision = plan.revision,
            ruleId = "baseline-not-required",
            reason = "verified baseline does not negotiate",
        )

        state.complete(CameraConnectionBarrier.FUNCTION_NEGOTIATED, evidence)

        assertTrue(state.completedBarriers.contains(CameraConnectionBarrier.FUNCTION_NEGOTIATED))
        assertEquals(evidence, state.evidence[CameraConnectionBarrier.FUNCTION_NEGOTIATED])
    }

    @Test
    fun planRevisionDoesNotReplayCompletedBarriersAndRecordsReason() {
        val state = CameraConnectionExecutionState.new(UUID.randomUUID(), 1, CameraCompatibilityFacts(), plan)
        state.complete(
            CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
            CameraConnectionEvidence.Observed(plan.revision, "pair-rule", "paired"),
        )
        val revised = plan.copy(revision = 2, revisionReason = "GATT discovery selected a stricter activation rule")

        state.revisePlan(revised)

        assertTrue(state.completedBarriers.contains(CameraConnectionBarrier.PAIRED_OR_RECONNECTED))
        assertEquals(2, state.plan.revision)
        assertEquals("GATT discovery selected a stricter activation rule", state.plan.revisionReason)
        assertFalse(state.shouldReplay(CameraConnectionBarrier.PAIRED_OR_RECONNECTED))
        assertTrue(state.shouldReplay(CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED))
        assertThrows(IllegalArgumentException::class.java) {
            state.complete(
                CameraConnectionBarrier.PAIRED_OR_RECONNECTED,
                CameraConnectionEvidence.Observed(2, "stricter-rule", "must not replay"),
            )
        }
    }
}

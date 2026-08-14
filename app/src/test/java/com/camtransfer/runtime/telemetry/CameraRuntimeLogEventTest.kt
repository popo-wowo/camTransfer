package com.camtransfer.runtime.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRuntimeLogEventTest {
    @Test
    fun rendersRequiredSchemaAndOptionalEvidenceInStableOrder() {
        val event = CameraRuntimeLogEvent.mediaCommand(
            event = CameraRuntimeEvent.DOWNLOAD_TRANSFER_VERIFIED,
            context = context(),
            owner = CameraRuntimeOwner.DOWNLOAD_RUNTIME,
            handle = 42,
            outcome = CameraRuntimeOutcome.SUCCESS,
            elapsedMs = 125,
            correlations = CameraRuntimeCorrelationIDs(
                commandID = CameraRuntimeCorrelationID.of("command-1"),
                batchID = CameraRuntimeCorrelationID.of("batch-1"),
                submissionID = CameraRuntimeCorrelationID.of("submission-1"),
                transferID = CameraRuntimeCorrelationID.of("transfer-1"),
            ),
        )

        assertEquals(
            "event=DOWNLOAD_TRANSFER_VERIFIED sessionID=session-1 generation=7 " +
                "executionState=DOWNLOADING owner=DOWNLOAD_RUNTIME handle=42 outcome=SUCCESS " +
                "elapsedMs=125 commandID=command-1 batchID=batch-1 submissionID=submission-1 " +
                "transferID=transfer-1",
            event.render(),
        )
    }

    @Test
    fun typedFactoriesKeepEventOwnerAndCorrelationNamesOutOfCallSites() {
        val event = CameraRuntimeLogEvent.catalog(
            event = CameraRuntimeEvent.CATALOG_INSTALLED,
            context = context(),
            outcome = CameraRuntimeOutcome.SUCCESS,
            catalogID = CameraRuntimeCorrelationID.of("catalog-2"),
        )

        val rendered = event.render()

        assertTrue(rendered.contains("event=CATALOG_INSTALLED"))
        assertTrue(rendered.contains("owner=CATALOG_RUNTIME"))
        assertTrue(rendered.contains("catalogID=catalog-2"))
    }

    @Test
    fun recordingSinkPreservesEmissionOrderAndCanFilterByTypedEvent() {
        val sink = RecordingCameraRuntimeTelemetrySink()
        sink.emit(
            CameraRuntimeLogEvent.runtime(
                event = CameraRuntimeEvent.RUNTIME_EXECUTION_TRANSITION,
                context = context(),
                outcome = CameraRuntimeOutcome.SUCCESS,
            )
        )
        sink.emit(
            CameraRuntimeLogEvent.catalog(
                event = CameraRuntimeEvent.CATALOG_QUERY_STARTED,
                context = context(),
            )
        )

        assertEquals(
            listOf(
                CameraRuntimeEvent.RUNTIME_EXECUTION_TRANSITION,
                CameraRuntimeEvent.CATALOG_QUERY_STARTED,
            ),
            sink.events.map { it.event },
        )
        assertEquals(1, sink.events(CameraRuntimeEvent.CATALOG_QUERY_STARTED).size)
    }

    @Test
    fun noOpSinkAcceptsEventsWithoutProductionWiring() {
        CameraRuntimeTelemetrySink.NONE.emit(
            CameraRuntimeLogEvent.service(
                event = CameraRuntimeEvent.SERVICE_CREATED,
                context = CameraRuntimeTelemetryContext.noSession(
                    executionState = CameraRuntimeExecutionState.IDLE,
                ),
            )
        )
    }

    @Test
    fun identifiersAndNumericEvidenceRejectUnsafeValues() {
        assertIllegalArgument { CameraRuntimeCorrelationID.of("session-1\nAuthorization: secret") }
        assertIllegalArgument {
            CameraRuntimeTelemetryContext(
                sessionID = CameraRuntimeCorrelationID.of("session-1"),
                generation = -1,
                executionState = CameraRuntimeExecutionState.IDLE,
            )
        }
        assertIllegalArgument {
            CameraRuntimeLogEvent.mediaCommand(
                event = CameraRuntimeEvent.DOWNLOAD_TRANSFER_VERIFIED,
                context = context(),
                owner = CameraRuntimeOwner.DOWNLOAD_RUNTIME,
                handle = -1,
            )
        }
        assertIllegalArgument {
            CameraRuntimeLogEvent.mediaCommand(
                event = CameraRuntimeEvent.DOWNLOAD_TRANSFER_VERIFIED,
                context = context(),
                owner = CameraRuntimeOwner.DOWNLOAD_RUNTIME,
                elapsedMs = -1,
            )
        }
    }

    @Test
    fun cameraDiagnosticIDIsStableOnlyWithinOneInstallationSalt() {
        val salt = "installation-salt-secret-123456".toByteArray()
        val first = CameraDiagnosticID.from("camera-secret", salt)
        val sameInstallation = CameraDiagnosticID.from("camera-secret", salt.copyOf())
        val otherInstallation = CameraDiagnosticID.from(
            "camera-secret",
            ByteArray(32) { index -> (index + 1).toByte() },
        )

        assertEquals(first, sameInstallation)
        assertFalse(first == otherInstallation)
        assertFalse(first.value.contains("camera-secret"))
    }

    private fun context() = CameraRuntimeTelemetryContext(
        sessionID = CameraRuntimeCorrelationID.of("session-1"),
        generation = 7,
        executionState = CameraRuntimeExecutionState.DOWNLOADING,
    )

    private fun assertIllegalArgument(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }
}

package com.camtransfer.runtime.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRuntimeLogEventTest {
    private val installationSalt = "installation-salt-secret-123456".toByteArray()

    @Test
    fun rendersStableFieldsAndRedactsSensitiveMetadata() {
        val cameraDiagnosticID = CameraDiagnosticID.from(
            cameraID = "camera-secret",
            installationSalt = installationSalt,
        )
        val event = CameraRuntimeLogEvent(
            event = CameraRuntimeEventName.of("command.completed"),
            stage = CameraRuntimeStageName.of("download.write"),
            cameraDiagnosticID = cameraDiagnosticID,
            sessionID = CameraRuntimeCorrelationID.of("session-1"),
            generation = 7,
            commandID = CameraRuntimeCorrelationID.of("command-1"),
            batchID = CameraRuntimeCorrelationID.of("batch-1"),
            outcome = CameraRuntimeOutcome.of("SUCCESS"),
            evidence = CameraRuntimeLogEvidence(
                transport = "PTP",
                commandType = "DOWNLOAD_WRITE",
                errorType = "NONE",
                elapsedMs = 125,
                bytes = 1_024,
            ),
        )

        val rendered = event.render()

        assertTrue(rendered.contains("event=command.completed"))
        assertTrue(rendered.contains("stage=download.write"))
        assertTrue(rendered.contains("generation=7"))
        assertTrue(rendered.contains("commandID=command-1"))
        assertTrue(rendered.contains("cameraDiagnosticID="))
        assertTrue(rendered.contains("transport=PTP"))
        assertTrue(rendered.contains("commandType=DOWNLOAD_WRITE"))
        assertTrue(rendered.contains("elapsedMs=125"))
        assertTrue(rendered.contains("bytes=1024"))
        assertFalse(rendered.contains("camera-secret"))
        assertFalse(rendered.contains("installation-salt-secret-123456"))
    }

    @Test
    fun cameraDiagnosticIDIsStableOnlyWithinOneInstallationSalt() {
        val first = CameraDiagnosticID.from("camera-secret", installationSalt)
        val sameInstallation = CameraDiagnosticID.from("camera-secret", installationSalt.copyOf())
        val otherInstallation = CameraDiagnosticID.from(
            "camera-secret",
            ByteArray(32) { index -> (index + 1).toByte() },
        )

        assertEquals(first, sameInstallation)
        assertFalse(first == otherInstallation)
    }

    @Test
    fun omitsAbsentOptionalIdentityFields() {
        val rendered = CameraRuntimeLogEvent(
            event = CameraRuntimeEventName.of("runtime.created"),
            stage = CameraRuntimeStageName.of("service.onCreate"),
            outcome = CameraRuntimeOutcome.of("SUCCESS"),
        ).render()

        assertFalse(rendered.contains("cameraDiagnosticID="))
        assertFalse(rendered.contains("sessionID="))
        assertFalse(rendered.contains("commandID="))
        assertFalse(rendered.contains("batchID="))
        assertFalse(rendered.contains("null"))
    }

    @Test
    fun structuredRuntimeFieldsRejectFreeTextAndLogInjection() {
        assertIllegalArgument {
            CameraRuntimeEventName.of("command.completed\npurchaseToken=secret")
        }
        assertIllegalArgument {
            CameraRuntimeStageName.of("download.write detail=secret")
        }
        assertIllegalArgument {
            CameraRuntimeOutcome.of("SUCCESS proofingToken=secret")
        }
        assertIllegalArgument {
            CameraRuntimeCorrelationID.of("session-1\nAuthorization: Bearer secret")
        }
    }

    private fun assertIllegalArgument(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }
}

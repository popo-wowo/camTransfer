package com.camtransfer.runtime.telemetry

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRuntimeLogEventTest {
    @Test
    fun rendersStableFieldsAndRedactsSensitiveMetadata() {
        val event = CameraRuntimeLogEvent(
            event = "command.completed",
            stage = "download.write",
            cameraID = "camera-secret",
            sessionID = "session-1",
            generation = 7,
            commandID = "command-1",
            batchID = "batch-1",
            outcome = "success",
            detail = "filename=DSCF0001.JPG",
        )

        val rendered = event.render()

        assertTrue(rendered.contains("event=command.completed"))
        assertTrue(rendered.contains("stage=download.write"))
        assertTrue(rendered.contains("generation=7"))
        assertTrue(rendered.contains("commandID=command-1"))
        assertTrue(rendered.contains("cameraIDHash="))
        assertTrue(rendered.contains("filename=[redacted]"))
        assertFalse(rendered.contains("camera-secret"))
        assertFalse(rendered.contains("DSCF0001.JPG"))
    }

    @Test
    fun omitsAbsentOptionalIdentityFields() {
        val rendered = CameraRuntimeLogEvent(
            event = "runtime.created",
            stage = "service.onCreate",
            outcome = "success",
        ).render()

        assertFalse(rendered.contains("cameraIDHash="))
        assertFalse(rendered.contains("sessionID="))
        assertFalse(rendered.contains("commandID="))
        assertFalse(rendered.contains("batchID="))
        assertFalse(rendered.contains("null"))
    }
}

package com.camtransfer.ble

import com.camtransfer.runtime.connection.CameraPairingAuthorizationFact
import com.camtransfer.service.DiagnosticLogRedactor
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraVendorBleConnectionDiagnosticsTest {
    @Test
    fun apStatesUseBoundedSymbolicLabelsInsteadOfPayloadBytes() {
        assertEquals("MISSING", CameraVendorBleConnectionDiagnostics.apStateLabel(null))
        assertEquals("MALFORMED", CameraVendorBleConnectionDiagnostics.apStateLabel(byteArrayOf(1)))
        assertEquals("LAUNCHING", CameraVendorBleConnectionDiagnostics.apStateLabel(byteArrayOf(0, 0x80.toByte())))
        assertEquals("READY", CameraVendorBleConnectionDiagnostics.apStateLabel(byteArrayOf(1, 0x80.toByte())))
        assertEquals("READY", CameraVendorBleConnectionDiagnostics.apStateLabel(byteArrayOf(3, 0x80.toByte())))
        assertEquals("OTHER_NOT_READY", CameraVendorBleConnectionDiagnostics.apStateLabel(byteArrayOf(2, 0x80.toByte())))
        assertEquals("OTHER_NOT_READY", CameraVendorBleConnectionDiagnostics.apStateLabel(byteArrayOf(0x7f, 0x6e)))
    }

    @Test
    fun rememberedAttemptDistinguishesSavedRecordFromExplicitAuthorizationAndReuse() {
        val session = UUID.fromString("00000000-0000-0000-0000-000000000111")
        val saved = CameraVendorBleConnectionDiagnostics.rememberedAttempt(
            session, 7, CameraPairingAuthorizationFact.SATISFIED, false,
        )
        val required = CameraVendorBleConnectionDiagnostics.rememberedAttempt(
            session, 8, CameraPairingAuthorizationFact.REQUIRED, true,
        )
        val missing = CameraVendorBleConnectionDiagnostics.rememberedAttempt(session, 9, null, false)

        assertTrue(saved.contains("connectionSessionID=$session connectionGeneration=7"))
        assertTrue(saved.contains("pairingAuthorizationFact=SATISFIED pairingAuthorizationSource=remembered_record"))
        assertTrue(saved.contains("handshakeMode=RememberedGallery reuseHandshake=false"))
        assertTrue(required.contains("pairingAuthorizationSource=explicit_required_fact"))
        assertTrue(required.contains("handshakeMode=RememberedGalleryAuthorizationRequired reuseHandshake=true"))
        assertTrue(missing.contains("pairingAuthorizationFact=UNKNOWN pairingAuthorizationSource=missing_fact"))
        assertFalse(saved.contains("payload"))
        assertEquals(saved, DiagnosticLogRedactor.redacted(saved))
    }
}

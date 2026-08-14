package com.camtransfer.ble

import com.camtransfer.runtime.connection.CameraPairingAuthorizationFact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraVendorBleHandshakeModePolicyTest {
    @Test
    fun rememberedGallerySkipsPairingWritesUnlessAuthorizationFactRequiresThem() {
        assertTrue(CameraVendorBleHandshakeMode.Pairing.shouldRunPairingHandshake)
        assertFalse(CameraVendorBleHandshakeMode.RememberedGallery.shouldRunPairingHandshake)
        assertTrue(CameraVendorBleHandshakeMode.RememberedGalleryAuthorizationRequired.shouldRunPairingHandshake)

        assertEquals(
            CameraVendorBleHandshakeMode.RememberedGallery,
            CameraVendorBleHandshakeMode.forRememberedGallery(CameraPairingAuthorizationFact.SATISFIED),
        )
        assertEquals(
            CameraVendorBleHandshakeMode.RememberedGalleryAuthorizationRequired,
            CameraVendorBleHandshakeMode.forRememberedGallery(CameraPairingAuthorizationFact.REQUIRED),
        )
    }
}

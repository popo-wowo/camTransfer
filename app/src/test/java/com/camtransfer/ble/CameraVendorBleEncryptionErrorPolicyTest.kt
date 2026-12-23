package com.camtransfer.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraVendorBleEncryptionErrorPolicyTest {
    @Test
    fun acceptsOnlyExplicitAuthenticationOrEncryptionStatuses() {
        assertTrue(CameraVendorBleEncryptionErrorPolicy.isInsufficientEncryption("Read failed: 5"))
        assertTrue(CameraVendorBleEncryptionErrorPolicy.isInsufficientEncryption("status 15"))
        assertTrue(CameraVendorBleEncryptionErrorPolicy.isInsufficientEncryption("GATT insufficient encryption"))
        assertFalse(CameraVendorBleEncryptionErrorPolicy.isInsufficientEncryption("GATT status 133"))
        assertFalse(CameraVendorBleEncryptionErrorPolicy.isInsufficientEncryption("Write failed: 50"))
        assertFalse(CameraVendorBleEncryptionErrorPolicy.isInsufficientEncryption("timeout"))
    }
}

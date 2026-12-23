package com.camtransfer.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class CameraVendorBondedDeviceSelectionPolicyTest {
    @Test
    fun exactScannedAddressWinsEvenWhenNamesAreDuplicated() {
        assertEquals(
            "AA:00:00:00:00:02",
            CameraVendorBondedDeviceSelectionPolicy.resolveAddress(
                scannedAddress = "AA:00:00:00:00:02",
                scannedName = "CAMERA",
                bondedDevices = listOf(
                    CameraVendorBondedDeviceIdentity("AA:00:00:00:00:01", "CAMERA"),
                    CameraVendorBondedDeviceIdentity("AA:00:00:00:00:02", "CAMERA"),
                ),
            ),
        )
    }

    @Test
    fun uniqueSameNameBondCanResolveRotatingAddress() {
        assertEquals(
            "AA:00:00:00:00:01",
            CameraVendorBondedDeviceSelectionPolicy.resolveAddress(
                scannedAddress = "BB:00:00:00:00:01",
                scannedName = "CAMERA",
                bondedDevices = listOf(
                    CameraVendorBondedDeviceIdentity("AA:00:00:00:00:01", "CAMERA"),
                ),
            ),
        )
    }

    @Test
    fun duplicateSameNameBondsFailClosed() {
        assertThrows(IllegalStateException::class.java) {
            CameraVendorBondedDeviceSelectionPolicy.resolveAddress(
                scannedAddress = "BB:00:00:00:00:01",
                scannedName = "CAMERA",
                bondedDevices = listOf(
                    CameraVendorBondedDeviceIdentity("AA:00:00:00:00:01", "CAMERA"),
                    CameraVendorBondedDeviceIdentity("AA:00:00:00:00:02", "CAMERA"),
                ),
            )
        }
    }

    @Test
    fun noMatchingBondKeepsScanAddressPathUnresolved() {
        assertNull(
            CameraVendorBondedDeviceSelectionPolicy.resolveAddress(
                scannedAddress = "BB:00:00:00:00:01",
                scannedName = "CAMERA",
                bondedDevices = listOf(
                    CameraVendorBondedDeviceIdentity("AA:00:00:00:00:01", "OTHER"),
                ),
            ),
        )
    }
}

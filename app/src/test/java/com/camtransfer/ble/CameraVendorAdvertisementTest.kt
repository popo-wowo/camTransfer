package com.camtransfer.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraVendorAdvertisementTest {
    private val ordinary = setOf(CameraVendorBleProfile.LEGACY_REMOTE_ADVERT)
    private val red = setOf(CameraVendorBleProfile.MODERN_SECURE_ADVERT)

    @Test
    fun ordinaryPayloadUsesFourBytesAfterTypeAndAllowsAbsentKey() {
        val value = CameraVendorAdvertisement.parse(ordinary, byteArrayOf(2, 1, 2, 3, 4, 0))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), (value as CameraVendorAdvertisement.Ordinary).pairingKey)
        assertNull((CameraVendorAdvertisement.parse(ordinary, null) as CameraVendorAdvertisement.Ordinary).pairingKey)
        assertNull(CameraVendorAdvertisement.parse(ordinary, byteArrayOf(2, 1, 2)))
        assertNull(CameraVendorAdvertisement.parse(ordinary, byteArrayOf(1, 1, 2, 3, 4)))
    }

    @Test
    fun redIdentityHasATypeAndExactSerialLengthAndNeverAWriteKey() {
        val payload = byteArrayOf(1) + "12345".encodeToByteArray()
        assertEquals("12345", (CameraVendorAdvertisement.parse(red, payload) as CameraVendorAdvertisement.Red).serialSuffix)
        assertNull(CameraVendorAdvertisement.parse(red, payload + 0))
        assertNull(CameraVendorAdvertisement.parse(red, payload.dropLast(1).toByteArray()))
        assertNull(CameraVendorAdvertisement.parse(red, byteArrayOf(2, 1, 2, 3, 4)))
        assertNull(CameraVendorAdvertisement.parse(emptySet(), null))
        assertNull(CameraVendorAdvertisement.parse(red, null))
    }
}

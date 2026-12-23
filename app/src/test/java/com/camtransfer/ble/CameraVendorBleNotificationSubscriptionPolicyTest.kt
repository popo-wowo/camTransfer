package com.camtransfer.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class CameraVendorBleNotificationSubscriptionPolicyTest {
    @Test
    fun handshakePreparationSubscribesOnlyProtocolStatusCharacteristics() {
        listOf(
            CameraVendorBleProfile.SECURE_STATUS_CHAR,
        ).forEach { uuid ->
            assertTrue(CameraVendorBleNotificationSubscriptionPolicy.shouldSubscribeDuringHandshake(uuid))
        }
        listOf(
            CameraVendorBleProfile.AP_STATE_CHAR,
            CameraVendorBleProfile.TRANSFER_STATE_CHAR,
            CameraVendorBleProfile.CAMERA_WIFI_SSID_CHAR,
            CameraVendorBleProfile.CAMERA_WIFI_PASSPHRASE_CHAR,
            CameraVendorBleProfile.CAMERA_WIFI_MAC_ADDRESS_CHAR,
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_CHAR,
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_EX_CHAR,
            CameraVendorBleProfile.IMAGE_RESIZE_SETTING_CHAR,
            CameraVendorBleProfile.LAUNCH_REQUEST_CHAR,
            UUID.randomUUID(),
        ).forEach { uuid ->
            assertFalse(CameraVendorBleNotificationSubscriptionPolicy.shouldSubscribeDuringHandshake(uuid))
        }
    }

    @Test
    fun secureStatusSubscriptionIsARequiredHandshakeGate() {
        assertTrue(
            CameraVendorBleNotificationSubscriptionPolicy.isRequiredDuringHandshake(
                CameraVendorBleProfile.SECURE_STATUS_CHAR,
            ),
        )
        assertFalse(
            CameraVendorBleNotificationSubscriptionPolicy.isRequiredDuringHandshake(
                CameraVendorBleProfile.AP_STATE_CHAR,
            ),
        )
    }
}

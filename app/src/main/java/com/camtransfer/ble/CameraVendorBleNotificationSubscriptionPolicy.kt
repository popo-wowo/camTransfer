package com.camtransfer.ble

import java.util.UUID

object CameraVendorBleNotificationSubscriptionPolicy {
    /**
     * Android has a single GATT operation queue. Subscribing every notify
     * characteristic before the pairing write lets optional subscriptions
     * time out and can leave the required pairing write busy or rejected.
     * Keep only protocol status channels in the handshake scope. Activation
     * code can add other channels when a capability explicitly needs them.
     */
    fun shouldSubscribeDuringHandshake(characteristicUuid: UUID): Boolean =
        characteristicUuid == CameraVendorBleProfile.SECURE_STATUS_CHAR

    fun isRequiredDuringHandshake(characteristicUuid: UUID): Boolean =
        characteristicUuid == CameraVendorBleProfile.SECURE_STATUS_CHAR
}

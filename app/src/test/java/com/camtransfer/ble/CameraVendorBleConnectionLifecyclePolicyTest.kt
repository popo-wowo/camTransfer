package com.camtransfer.ble

import android.bluetooth.BluetoothProfile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraVendorBleConnectionLifecyclePolicyTest {
    @Test
    fun currentGattDisconnectClearsLiveConnectionReferences() {
        assertTrue(
            CameraVendorBleConnectionLifecyclePolicy.shouldClearLiveConnection(
                callbackBelongsToCurrentGatt = true,
                newState = BluetoothProfile.STATE_DISCONNECTED,
            ),
        )
    }

    @Test
    fun staleGattDisconnectDoesNotClearNewConnectionReferences() {
        assertFalse(
            CameraVendorBleConnectionLifecyclePolicy.shouldClearLiveConnection(
                callbackBelongsToCurrentGatt = false,
                newState = BluetoothProfile.STATE_DISCONNECTED,
            ),
        )
    }
}

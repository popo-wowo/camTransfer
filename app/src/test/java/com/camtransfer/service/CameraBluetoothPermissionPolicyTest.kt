package com.camtransfer.service

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraBluetoothPermissionPolicyTest {
    @Test
    fun preAndroid12CanReadSystemBondsWithoutBluetoothConnectPermission() {
        assertTrue(
            CameraBluetoothPermissionPolicy.canReadSystemBonds(
                sdkInt = Build.VERSION_CODES.R,
                hasBluetoothConnectPermission = false,
            )
        )
    }

    @Test
    fun android12AndAboveRequiresBluetoothConnectPermissionToReadSystemBonds() {
        assertFalse(
            CameraBluetoothPermissionPolicy.canReadSystemBonds(
                sdkInt = Build.VERSION_CODES.S,
                hasBluetoothConnectPermission = false,
            )
        )
        assertTrue(
            CameraBluetoothPermissionPolicy.canReadSystemBonds(
                sdkInt = Build.VERSION_CODES.S,
                hasBluetoothConnectPermission = true,
            )
        )
    }

    @Test
    fun deniedBluetoothConnectPermissionDoesNotReadDeviceIdentity() {
        var readCount = 0

        val identity = CameraBluetoothPermissionPolicy.readableIdentity(
            sdkInt = Build.VERSION_CODES.S,
            hasBluetoothConnectPermission = false,
            readName = { readCount += 1; "X-T5" },
            readAddress = { readCount += 1; "AA:BB:CC:DD:EE:FF" },
        )

        assertEquals(CameraBluetoothDeviceIdentity(), identity)
        assertEquals(0, readCount)
    }

    @Test
    fun revokedBluetoothPermissionDuringReadReturnsEmptyIdentity() {
        val identity = CameraBluetoothPermissionPolicy.readableIdentity(
            sdkInt = Build.VERSION_CODES.S,
            hasBluetoothConnectPermission = true,
            readName = { throw SecurityException("revoked") },
            readAddress = { "AA:BB:CC:DD:EE:FF" },
        )

        assertEquals(CameraBluetoothDeviceIdentity(), identity)
    }

    @Test
    fun grantedBluetoothPermissionReadsNameAndAddress() {
        val identity = CameraBluetoothPermissionPolicy.readableIdentity(
            sdkInt = Build.VERSION_CODES.S,
            hasBluetoothConnectPermission = true,
            readName = { "X-T5" },
            readAddress = { "AA:BB:CC:DD:EE:FF" },
        )

        assertEquals(
            CameraBluetoothDeviceIdentity(
                name = "X-T5",
                address = "AA:BB:CC:DD:EE:FF",
            ),
            identity,
        )
    }
}

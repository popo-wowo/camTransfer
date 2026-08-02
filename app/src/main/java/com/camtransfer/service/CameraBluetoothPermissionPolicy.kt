package com.camtransfer.service

import android.annotation.SuppressLint
import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

data class CameraBluetoothDeviceIdentity(
    val name: String? = null,
    val address: String? = null,
)

object CameraBluetoothPermissionPolicy {
    fun canReadSystemBonds(
        sdkInt: Int,
        hasBluetoothConnectPermission: Boolean,
    ): Boolean =
        sdkInt < Build.VERSION_CODES.S || hasBluetoothConnectPermission

    fun canReadSystemBonds(context: Context): Boolean =
        canReadSystemBonds(
            sdkInt = Build.VERSION.SDK_INT,
            hasBluetoothConnectPermission = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED,
        )

    fun readableIdentity(
        sdkInt: Int,
        hasBluetoothConnectPermission: Boolean,
        readName: () -> String?,
        readAddress: () -> String?,
    ): CameraBluetoothDeviceIdentity {
        if (!canReadSystemBonds(sdkInt, hasBluetoothConnectPermission)) {
            return CameraBluetoothDeviceIdentity()
        }
        return runCatching {
            CameraBluetoothDeviceIdentity(
                name = readName(),
                address = readAddress(),
            )
        }.getOrDefault(CameraBluetoothDeviceIdentity())
    }

    @SuppressLint("MissingPermission")
    fun readableIdentity(
        context: Context,
        device: BluetoothDevice,
    ): CameraBluetoothDeviceIdentity = readableIdentity(
        sdkInt = Build.VERSION.SDK_INT,
        hasBluetoothConnectPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED,
        readName = { device.name },
        readAddress = { device.address },
    )
}

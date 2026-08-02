package com.camtransfer.service

import android.annotation.SuppressLint
import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

data class CameraBluetoothDeviceIdentity(
    val name: String? = null,
    val address: String? = null,
)

data class CameraBluetoothDeviceSnapshot(
    val name: String? = null,
    val address: String? = null,
    val bondState: Int? = null,
    val type: Int? = null,
) {
    val identity: CameraBluetoothDeviceIdentity
        get() = CameraBluetoothDeviceIdentity(name = name, address = address)
}

data class CameraBluetoothBondedDevice(
    val device: BluetoothDevice,
    val snapshot: CameraBluetoothDeviceSnapshot,
)

enum class CameraBluetoothUnavailableReason {
    MissingPermission,
    PermissionRevoked,
}

sealed interface CameraBluetoothRead<out T> {
    data class Available<T>(val value: T) : CameraBluetoothRead<T>
    data class Unavailable(
        val reason: CameraBluetoothUnavailableReason,
    ) : CameraBluetoothRead<Nothing>
}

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
    ): CameraBluetoothDeviceIdentity = readableSnapshot(
        sdkInt = sdkInt,
        hasBluetoothConnectPermission = hasBluetoothConnectPermission,
        readName = readName,
        readAddress = readAddress,
        readBondState = { null },
        readType = { null },
    ).identity

    fun readableSnapshot(
        sdkInt: Int,
        hasBluetoothConnectPermission: Boolean,
        readName: () -> String?,
        readAddress: () -> String?,
        readBondState: () -> Int?,
        readType: () -> Int?,
    ): CameraBluetoothDeviceSnapshot {
        if (!canReadSystemBonds(sdkInt, hasBluetoothConnectPermission)) {
            return CameraBluetoothDeviceSnapshot()
        }
        return try {
            CameraBluetoothDeviceSnapshot(
                name = readName(),
                address = readAddress(),
                bondState = readBondState(),
                type = readType(),
            )
        } catch (_: SecurityException) {
            CameraBluetoothDeviceSnapshot()
        }
    }

    @SuppressLint("MissingPermission")
    fun readableIdentity(
        context: Context,
        device: BluetoothDevice,
    ): CameraBluetoothDeviceIdentity = readableSnapshot(context, device).identity

    @SuppressLint("MissingPermission")
    fun readableSnapshot(
        context: Context,
        device: BluetoothDevice,
    ): CameraBluetoothDeviceSnapshot = when (val result = readableSnapshotResult(context, device)) {
        is CameraBluetoothRead.Available -> result.value
        is CameraBluetoothRead.Unavailable -> CameraBluetoothDeviceSnapshot()
    }

    @SuppressLint("MissingPermission")
    fun readableSnapshotResult(
        context: Context,
        device: BluetoothDevice,
    ): CameraBluetoothRead<CameraBluetoothDeviceSnapshot> {
        if (!canReadSystemBonds(context)) {
            return CameraBluetoothRead.Unavailable(CameraBluetoothUnavailableReason.MissingPermission)
        }
        return try {
            CameraBluetoothRead.Available(readDeviceSnapshot(device))
        } catch (_: SecurityException) {
            CameraBluetoothRead.Unavailable(CameraBluetoothUnavailableReason.PermissionRevoked)
        }
    }

    fun <D, R> readableBondedDevices(
        sdkInt: Int,
        hasBluetoothConnectPermission: Boolean,
        readDevices: () -> List<D>,
        readSnapshot: (D) -> R,
    ): CameraBluetoothRead<List<R>> {
        if (!canReadSystemBonds(sdkInt, hasBluetoothConnectPermission)) {
            return CameraBluetoothRead.Unavailable(CameraBluetoothUnavailableReason.MissingPermission)
        }
        return try {
            CameraBluetoothRead.Available(readDevices().map(readSnapshot))
        } catch (_: SecurityException) {
            CameraBluetoothRead.Unavailable(CameraBluetoothUnavailableReason.PermissionRevoked)
        }
    }

    @SuppressLint("MissingPermission")
    fun readableBondedDevices(
        context: Context,
    ): CameraBluetoothRead<List<CameraBluetoothBondedDevice>> =
        readableBondedDevices(
            sdkInt = Build.VERSION.SDK_INT,
            hasBluetoothConnectPermission = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED,
            readDevices = {
                val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                manager.adapter?.bondedDevices?.toList().orEmpty()
            },
            readSnapshot = { device ->
                CameraBluetoothBondedDevice(
                    device = device,
                    snapshot = readDeviceSnapshot(device),
                )
            },
        )

    @SuppressLint("MissingPermission")
    private fun readDeviceSnapshot(device: BluetoothDevice): CameraBluetoothDeviceSnapshot =
        CameraBluetoothDeviceSnapshot(
            name = device.name,
            address = device.address,
            bondState = device.bondState,
            type = device.type,
        )
}

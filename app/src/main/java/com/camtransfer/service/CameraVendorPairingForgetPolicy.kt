package com.camtransfer.service

enum class CameraForgetPairingResult { FORGOTTEN, SYSTEM_SETTINGS_REQUIRED, STALE_TARGET, SESSION_BUSY, UNCONFIRMED }

object CameraVendorPairingForgetPolicy {
    internal fun ownedAddress(
        target: CameraVendorPairedCameraRecord,
        records: List<CameraVendorPairedCameraRecord>,
    ): String? {
        val address = target.bluetoothAddress?.let(::normalizeBluetoothAddress) ?: return null
        if (!android.bluetooth.BluetoothAdapter.checkBluetoothAddress(address)) return null
        return address.takeIf {
            records.count { it.bluetoothAddress?.let(::normalizeBluetoothAddress) == address } == 1
        }
    }

    fun canUseSystemBondAsRememberedPairing(
        bluetoothAddress: String,
        deletedBluetoothAddresses: Set<String>,
    ): Boolean {
        return normalizeBluetoothAddress(bluetoothAddress) !in deletedBluetoothAddresses.mapTo(mutableSetOf()) {
            normalizeBluetoothAddress(it)
        }
    }

    fun shouldPromptSystemBondRemovalBeforeFreshPairing(bondState: Int): Boolean =
        bondState != android.bluetooth.BluetoothDevice.BOND_NONE

    fun remainingSystemBondAddresses(
        requestedAddresses: Collection<String>,
        systemBonds: List<CameraVendorSystemBluetoothBond>,
    ): List<String> {
        val requested = requestedAddresses
            .filter { it.isNotBlank() }
            .mapTo(mutableSetOf(), ::normalizeBluetoothAddress)
        if (requested.isEmpty()) return emptyList()
        return systemBonds
            .filter { it.bondState != android.bluetooth.BluetoothDevice.BOND_NONE }
            .map { it.address }
            .filter { it.isNotBlank() }
            .map(::normalizeBluetoothAddress)
            .filter { it in requested }
            .distinct()
    }

    fun systemBondRemovalMessage(deviceName: String?): String {
        val name = deviceName?.takeIf { it.isNotBlank() } ?: "这台相机"
        return "手机系统里还保留着 $name 的蓝牙配对记录。\n" +
            "请先到 系统设置 > 蓝牙 > $name，点“取消配对/忽略此设备”，然后回到 App 重新配对。"
    }

    fun normalizeBluetoothAddress(bluetoothAddress: String): String =
        bluetoothAddress.trim().uppercase()
}

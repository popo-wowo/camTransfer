package com.camtransfer.service

import android.content.Context
import android.content.SharedPreferences
import com.camtransfer.wifi.CameraVendorWifiNetworkConfiguration

data class CameraVendorPairedCameraRecord(
    val deviceName: String,
    val serialNumber: String,
    val wifiConfigurations: List<CameraVendorWifiNetworkConfiguration>,
    val bluetoothAddress: String? = null,
    val cameraId: String = "",
    val registeredTerminalName: String? = null,
    val localDisplayName: String? = null,
    val lastConnectedAtMillis: Long = 0L,
)

internal data class RemovedCameraPairing(val ownedBluetoothAddress: String?, val lastRecord: Boolean)

class CameraVendorPairedCameraStore(context: Context) {
    private val prefs = context.getSharedPreferences("camera_vendor_pairing", Context.MODE_PRIVATE)

    fun load(): CameraVendorPairedCameraRecord? =
        CameraVendorPairedCameraStorePolicy.selectedRecord(
            records = loadAll(),
            selectedCameraId = prefs.getString(KEY_SELECTED_CAMERA_ID, null),
        )

    private fun legacyRecord(): CameraVendorPairedCameraRecord? {
        val deviceName = prefs.getString(KEY_DEVICE_NAME, null)?.takeIf { it.isNotBlank() }
            ?: return null
        val serialNumber = prefs.getString(KEY_SERIAL_NUMBER, "") ?: ""
        val wifiConfigurations = prefs.getString(KEY_WIFI_CONFIGURATIONS, null)
            ?.takeIf { it.isNotEmpty() }
            ?.split("\n")
            ?.map { CameraVendorPairedCameraStorePolicy.decodeWifiConfiguration(it) ?: return null }
            .orEmpty()
        val bluetoothAddress = prefs.getString(KEY_BLUETOOTH_ADDRESS, null)?.takeIf { it.isNotBlank() }
        return CameraVendorPairedCameraRecord(
            deviceName = deviceName,
            serialNumber = serialNumber,
            wifiConfigurations = wifiConfigurations,
            bluetoothAddress = bluetoothAddress,
            cameraId = prefs.getString(KEY_CAMERA_ID, null)?.takeIf { it.isNotBlank() }
                ?: CameraVendorCameraIdentityPolicy.cameraId(
                    serialNumber = serialNumber,
                    deviceName = deviceName,
                    bluetoothAddress = bluetoothAddress,
                    wifiSsid = wifiConfigurations.firstOrNull()?.ssid,
                ),
            registeredTerminalName = prefs.getString(KEY_REGISTERED_TERMINAL_NAME, null)?.takeIf { it.isNotBlank() },
        )
    }

    fun load(cameraId: String): CameraVendorPairedCameraRecord? =
        if (cameraId.isBlank()) {
            load()
        } else {
            loadAll().firstOrNull { it.cameraId == cameraId }
        }

    fun loadAll(): List<CameraVendorPairedCameraRecord> {
        if (prefs.contains(KEY_CAMERA_RECORDS) || prefs.getBoolean(KEY_MULTI_CAMERA_MIGRATED, false)) {
            // A damaged multi-record store cannot be reconstructed from a one-camera mirror.
            return CameraVendorPairedCameraStorePolicy.decodeRecords(prefs.getString(KEY_CAMERA_RECORDS, null))
        }
        return listOfNotNull(legacyRecord())
    }

    fun selectedCameraId(): String? =
        load()?.cameraId

    internal fun selectionRevision(cameraId: String): Long? = synchronized(prefs) {
        prefs.getLong(KEY_SELECTION_REVISION, 0L).takeIf { cameraId.isNotBlank() && selectedCameraId() == cameraId }
    }

    private fun SharedPreferences.Editor.advanceSelectionRevision(): SharedPreferences.Editor =
        putLong(KEY_SELECTION_REVISION, prefs.getLong(KEY_SELECTION_REVISION, 0L) + 1)

    fun select(cameraId: String): Unit = synchronized(prefs) {
        if (selectedCameraId() == cameraId || loadAll().none { it.cameraId == cameraId }) return
        prefs.edit().advanceSelectionRevision().putString(KEY_SELECTED_CAMERA_ID, cameraId).apply()
    }

    fun save(record: CameraVendorPairedCameraRecord): Unit = synchronized(prefs) {
        require(record.cameraId.isNotBlank()) { "No stable pairing identity" }
        val existing = loadAll()
        check(existing.isNotEmpty() || (!prefs.contains(KEY_CAMERA_RECORDS) &&
            !prefs.getBoolean(KEY_MULTI_CAMERA_MIGRATED, false) && !prefs.contains(KEY_DEVICE_NAME))) {
            "Saved camera registrations could not be decoded"
        }
        val update = CameraVendorPairedCameraStorePolicy.saveAndSelect(existing, record)
        val encoded = CameraVendorPairedCameraStorePolicy.encodeRecords(update.records)
        check(CameraVendorPairedCameraStorePolicy.decodeRecords(encoded) == update.records) {
            "Pairing data did not round-trip"
        }
        prefs.edit().advanceSelectionRevision()
            .putString(KEY_CAMERA_RECORDS, encoded)
            .putStringSet(KEY_DELETED_BLUETOOTH_ADDRESSES, deletedBluetoothAddresses() -
                CameraVendorPairingForgetPolicy.normalizeBluetoothAddress(record.bluetoothAddress.orEmpty()))
            .putString(KEY_SELECTED_CAMERA_ID, update.selectedCameraId)
            .putBoolean(KEY_MULTI_CAMERA_MIGRATED, true)
            .writeLegacyRecord(record)
            .apply()
    }

    internal fun remove(cameraId: String, expectedRevision: Long): RemovedCameraPairing? = synchronized(prefs) {
        val records = loadAll()
        val selected = load()
        if (cameraId.isBlank() || selected?.cameraId != cameraId || selectionRevision(cameraId) != expectedRevision) {
            return null
        }
        val ownedAddress = CameraVendorPairingForgetPolicy.ownedAddress(selected, records)
        val remaining = CameraVendorPairedCameraStorePolicy.remove(records, cameraId)
        val next = CameraVendorPairedCameraStorePolicy.selectedRecord(remaining, null)
        val editor = prefs.edit().advanceSelectionRevision()
        if (next == null) {
            editor.remove(KEY_CAMERA_RECORDS).remove(KEY_SELECTED_CAMERA_ID).remove(KEY_MULTI_CAMERA_MIGRATED)
        } else {
            editor.putString(KEY_CAMERA_RECORDS, CameraVendorPairedCameraStorePolicy.encodeRecords(remaining))
                .putString(KEY_SELECTED_CAMERA_ID, next.cameraId)
                .putBoolean(KEY_MULTI_CAMERA_MIGRATED, true)
        }
        if (ownedAddress != null) {
            editor.putStringSet(KEY_DELETED_BLUETOOTH_ADDRESSES, deletedBluetoothAddresses() + ownedAddress)
        }
        editor.writeLegacyRecord(next).apply()
        RemovedCameraPairing(ownedAddress, lastRecord = next == null)
    }

    private fun SharedPreferences.Editor.writeLegacyRecord(record: CameraVendorPairedCameraRecord?): SharedPreferences.Editor =
        putString(KEY_DEVICE_NAME, record?.deviceName)
            .putString(KEY_SERIAL_NUMBER, record?.serialNumber)
            .putString(
                KEY_WIFI_CONFIGURATIONS,
                record?.wifiConfigurations?.joinToString("\n", transform = CameraVendorPairedCameraStorePolicy::encodeWifiConfiguration),
            )
            .putString(KEY_BLUETOOTH_ADDRESS, record?.bluetoothAddress)
            .putString(KEY_CAMERA_ID, record?.cameraId)
            .putString(KEY_REGISTERED_TERMINAL_NAME, record?.registeredTerminalName)

    fun renameLocalDisplayName(cameraId: String, localDisplayName: String?): Unit = synchronized(prefs) {
        val records = loadAll()
        if (records.none { it.cameraId == cameraId }) return
        val normalizedName = localDisplayName?.trim()?.takeIf { it.isNotBlank() }
        val updated = CameraVendorPairedCameraStorePolicy.renameLocalDisplayName(
            records = records,
            cameraId = cameraId,
            localDisplayName = normalizedName,
        )
        prefs.edit()
            .putString(KEY_CAMERA_RECORDS, CameraVendorPairedCameraStorePolicy.encodeRecords(updated))
            .putBoolean(KEY_MULTI_CAMERA_MIGRATED, true)
            .apply()
    }

    fun deletedBluetoothAddresses(): Set<String> =
        prefs.getStringSet(KEY_DELETED_BLUETOOTH_ADDRESSES, emptySet())
            .orEmpty()
            .mapTo(mutableSetOf(), CameraVendorPairingForgetPolicy::normalizeBluetoothAddress)

    private companion object {
        const val KEY_SELECTION_REVISION = "selection_revision"
        const val KEY_CAMERA_RECORDS = "camera_records"
        const val KEY_SELECTED_CAMERA_ID = "selected_camera_id"
        const val KEY_MULTI_CAMERA_MIGRATED = "multi_camera_migrated"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_SERIAL_NUMBER = "serial_number"
        const val KEY_WIFI_CONFIGURATIONS = "wifi_configurations"
        const val KEY_BLUETOOTH_ADDRESS = "bluetooth_address"
        const val KEY_CAMERA_ID = "camera_id"
        const val KEY_REGISTERED_TERMINAL_NAME = "registered_terminal_name"
        const val KEY_DELETED_BLUETOOTH_ADDRESSES = "deleted_bluetooth_addresses"
    }
}

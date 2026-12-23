package com.camtransfer.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import java.util.UUID
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

private const val TAG = "CameraVendorBleScanner"

class CameraVendorBleScanner(private val context: Context) {

    @SuppressLint("MissingPermission")
    fun scan(): Flow<ScanResult> = callbackFlow {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val scanner = manager.adapter.bluetoothLeScanner
            ?: throw IllegalStateException("蓝牙未开启")

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (isLikelyCameraVendorCamera(result)) {
                    Log.d(TAG, "Camera match detected")
                    trySend(result)
                }
            }
            override fun onScanFailed(errorCode: Int) {
                Log.e(TAG, "Scan failed: $errorCode")
                close(Exception("BLE scan failed: $errorCode"))
            }
        }

        val filters = CameraVendorBleProfile.CAMERA_VENDOR_ADVERT_UUIDS.map { uuid ->
            ScanFilter.Builder().setServiceUuid(ParcelUuid(uuid)).build()
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        scanner.startScan(filters, settings, callback)
        Log.d(TAG, "Scan started with ${filters.size} UUID filters")

        awaitClose {
            scanner.stopScan(callback)
            Log.d(TAG, "Scan stopped")
        }
    }

    @SuppressLint("MissingPermission")
    fun scanAll(): Flow<ScanResult> = callbackFlow {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val scanner = manager.adapter.bluetoothLeScanner
            ?: throw IllegalStateException("蓝牙未开启")

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (isLikelyCameraVendorCamera(result)) {
                    Log.d(TAG, "Camera match detected during unfiltered scan")
                    trySend(result)
                }
            }
            override fun onScanFailed(errorCode: Int) {
                close(Exception("BLE scan failed: $errorCode"))
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        scanner.startScan(null, settings, callback)
        Log.d(TAG, "Unfiltered scan started")

        awaitClose {
            scanner.stopScan(callback)
        }
    }

    companion object {
        fun isLikelyCameraVendorCamera(result: ScanResult): Boolean = advertisement(result) != null

        internal fun advertisement(result: ScanResult): CameraVendorAdvertisement? {
            val record = result.scanRecord ?: return null
            return CameraVendorAdvertisement.parse(
                record.serviceUuids.orEmpty().map { it.uuid },
                record.getManufacturerSpecificData(CameraVendorAdvertisement.MANUFACTURER_ID),
            )
        }
    }
}

// The company identifier is the ScanRecord map key. Android has already stripped it from the payload.
internal sealed interface CameraVendorAdvertisement {
    class Ordinary(val pairingKey: ByteArray?) : CameraVendorAdvertisement
    class Red(val serialSuffix: String?) : CameraVendorAdvertisement

    companion object {
        const val MANUFACTURER_ID = 1240

        fun parse(services: Collection<UUID>, manufacturerData: ByteArray?): CameraVendorAdvertisement? {
            if (CameraVendorBleProfile.LEGACY_REMOTE_ADVERT in services ||
                CameraVendorBleProfile.LEGACY_REFERENCE_APP_ADVERT in services
            ) {
                if (manufacturerData == null || manufacturerData.isEmpty()) return Ordinary(null)
                if (manufacturerData.size < 5 || manufacturerData[0] != 2.toByte()) return null
                return Ordinary(manufacturerData.copyOfRange(1, 5))
            }
            if (manufacturerData == null) return null
            if (manufacturerData.isEmpty()) {
                val redService = CameraVendorBleProfile.MODERN_SECURE_ADVERT in services ||
                    CameraVendorBleProfile.MODERN_PAIR_SERVICE in services
                return if (redService) Red(null) else null
            }
            if (manufacturerData.size != 6 || manufacturerData[0] != 1.toByte()) return null
            val serial = manufacturerData.copyOfRange(1, 6).decodeToString(throwOnInvalidSequence = false)
            if (serial.length != 5 || serial.any { it.isISOControl() || it == '\uFFFD' }) return null
            return Red(serial)
        }
    }
}

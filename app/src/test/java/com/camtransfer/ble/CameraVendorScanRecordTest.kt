package com.camtransfer.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CameraVendorScanRecordTest {
    @Test
    fun scannerRequiresActualManufacturerKeyEvenWhenForeignDataLooksLikeFujifilm() {
        val payload = byteArrayOf(1) + "ABC12".encodeToByteArray()
        fun scan(company: Int, data: ByteArray): ScanResult {
            val field = byteArrayOf((data.size + 3).toByte(), 0xFF.toByte(), company.toByte(), (company ushr 8).toByte()) + data
            val record = ScanRecord::class.java.getMethod("parseFromBytes", ByteArray::class.java).invoke(null, field) as ScanRecord
            val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("02:00:00:00:00:02")
            return ScanResult(device, record, -60, 0)
        }
        val red = CameraVendorBleScanner.advertisement(scan(1240, payload))
        assertEquals("ABC12", (red as CameraVendorAdvertisement.Red).serialSuffix)
        assertNull(CameraVendorBleScanner.advertisement(scan(1239, payload)))
        assertNull(CameraVendorBleScanner.advertisement(scan(1239, byteArrayOf(0xD8.toByte(), 0x04) + payload)))
    }
}

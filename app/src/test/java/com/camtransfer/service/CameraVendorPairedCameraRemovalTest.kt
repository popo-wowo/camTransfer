package com.camtransfer.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CameraVendorPairedCameraRemovalTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = CameraVendorPairedCameraStore(context)
    private val first = CameraVendorPairedCameraRecord(
        "same model", "", emptyList(), "AA:BB:CC:DD:EE:01", "A", "terminal-A",
    )
    private val second = first.copy(cameraId = "B", bluetoothAddress = "AA:BB:CC:DD:EE:02", registeredTerminalName = "terminal-B")

    @Test
    fun damagedOrPartlyDecodedStoreCannotRestoreMirrorOrOverwriteUnparsedCameras() {
        store.save(first)
        val prefs = context.getSharedPreferences("camera_vendor_pairing", Context.MODE_PRIVATE)
        val valid = requireNotNull(prefs.getString("camera_records", null))
        for (raw in listOf("broken", "$valid\nbroken", "$valid\n$valid", "A|cam||addr|0|bad-wifi")) {
            prefs.edit().putString("camera_records", raw).apply()
            assertNull(store.load())
            assertNull(store.remove("A", 1))
            store.renameLocalDisplayName("A", "new name")
            assertTrue(runCatching { store.save(second) }.isFailure)
            assertEquals(raw, prefs.getString("camera_records", null))
        }
    }

    @Test
    fun validSingleRecordSurvivesMigrationAndNoSerialCamerasDoNotAliasByName() {
        val prefs = context.getSharedPreferences("camera_vendor_pairing", Context.MODE_PRIVATE)
        prefs.edit().putString("device_name", first.deviceName).putString("camera_id", "old-id")
            .putString("bluetooth_address", first.bluetoothAddress).apply()
        val key = CameraVendorCameraIdentityPolicy.cameraId("", second.deviceName, second.bluetoothAddress)
        assertEquals(second.bluetoothAddress, key)
        store.save(second.copy(cameraId = key))
        assertEquals(setOf("old-id", key), CameraVendorPairedCameraStore(context).loadAll().map { it.cameraId }.toSet())
        assertFalse(CameraVendorCameraIdentityPolicy.matches(
            first.copy(cameraId = "same_name"), "same_name", "", "same_name", second.bluetoothAddress,
        ))
    }

    @Test
    fun changedSelectionRejectsOldConfirmationEvenAfterSwitchingBack() {
        store.save(second)
        store.save(first)
        val revision = requireNotNull(store.selectionRevision("A"))
        store.select("B")
        assertNull(store.remove("A", revision))
        assertNull(store.remove("", revision))
        assertNull(store.remove("unknown", revision))
        store.select("A")
        assertNull(store.remove("A", revision))
        assertEquals(setOf(first, second), store.loadAll().toSet())
        assertTrue(store.deletedBluetoothAddresses().isEmpty())
    }

    @Test
    fun removesOnlyConfirmedCameraAndMigratesLegacyMirrorToSurvivor() {
        store.save(second)
        store.save(first)
        val revision = requireNotNull(store.selectionRevision("A"))
        assertEquals(RemovedCameraPairing(first.bluetoothAddress, false), store.remove("A", revision))
        assertNull(store.remove("A", revision))
        assertEquals(setOf(first.bluetoothAddress), store.deletedBluetoothAddresses())
        val reopened = CameraVendorPairedCameraStore(context)
        assertEquals(listOf(second), reopened.loadAll())
        assertEquals(second, reopened.load())
        val prefs = context.getSharedPreferences("camera_vendor_pairing", Context.MODE_PRIVATE)
        assertEquals("B", prefs.getString("camera_id", null))
        assertEquals("terminal-B", prefs.getString("registered_terminal_name", null))
        val last = reopened.remove("B", requireNotNull(reopened.selectionRevision("B")))
        assertEquals(RemovedCameraPairing(second.bluetoothAddress, true), last)
        assertNull(reopened.load())
        assertFalse(prefs.contains("camera_id"))
    }

    @Test
    fun missingBluetoothAccessReportsLocalRemovalAndKeepsOtherRegistration() = runBlocking {
        store.save(second)
        store.save(first)
        val service = CameraService(context)
        val result = service.forgetPairing("A", requireNotNull(store.selectionRevision("A")))
        assertEquals(CameraForgetPairingResult.SYSTEM_SETTINGS_REQUIRED, result)
        assertEquals(listOf(second), CameraVendorPairedCameraStore(context).loadAll())
        assertEquals(CameraForgetPairingResult.STALE_TARGET, service.forgetPairing("A", 0))
    }

    @Test
    fun sharedOrAbsentAddressCannotAuthorizeSystemBondRemoval() {
        store.save(second.copy(bluetoothAddress = first.bluetoothAddress?.lowercase()))
        store.save(first)
        assertNull(store.remove("A", requireNotNull(store.selectionRevision("A")))?.ownedBluetoothAddress)
        assertTrue(store.deletedBluetoothAddresses().isEmpty())
        store.save(first.copy(bluetoothAddress = null))
        assertNull(store.remove("A", requireNotNull(store.selectionRevision("A")))?.ownedBluetoothAddress)
    }
}

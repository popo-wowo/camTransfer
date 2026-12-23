package com.camtransfer.service

object CameraVendorCameraIdentityPolicy {
    fun cameraId(
        serialNumber: String?,
        deviceName: String?,
        bluetoothAddress: String? = null,
        wifiSsid: String? = null,
    ): String {
        val serial = serialNumber.cleanedIdentityPart()
        val name = deviceName.cleanedIdentityPart()
        if (serial.isNotBlank() && name.isNotBlank()) return "${serial}_$name"

        // Display names and SSIDs are shared by different cameras.
        return serial.ifBlank { bluetoothAddress.cleanedAddress() }
    }

    fun matches(
        remembered: CameraVendorPairedCameraRecord,
        candidateCameraId: String?,
        candidateSerialNumber: String?,
        candidateDeviceName: String?,
        candidateBluetoothAddress: String?,
    ): Boolean {
        val rememberedId = remembered.cameraId.cleanedIdentityPart()
        val candidateId = candidateCameraId.cleanedIdentityPart()
        val rememberedSerial = remembered.serialNumber.cleanedIdentityPart()
        val candidateSerial = candidateSerialNumber.cleanedIdentityPart()
        if (rememberedSerial.isNotBlank()) {
            if (candidateSerial != rememberedSerial) return false
            val canonical = "${rememberedSerial}_${remembered.deviceName.trim()}"
            return rememberedId != canonical || candidateId == canonical
        }

        val rememberedAddress = remembered.bluetoothAddress.cleanedAddress()
        val candidateAddress = candidateBluetoothAddress.cleanedAddress()
        if (rememberedAddress.isNotBlank() && candidateAddress.isNotBlank()) return rememberedAddress == candidateAddress

        return false
    }

    private fun String?.cleanedIdentityPart(): String =
        this?.trim().orEmpty()

    private fun String?.cleanedAddress(): String =
        this?.trim()?.uppercase().orEmpty()
}

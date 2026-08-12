package com.camtransfer.ble

import java.security.MessageDigest

object CameraVendorBleTransferActivationPolicy {
    private val ResizeDisabledPayload = byteArrayOf(0x00)
    private val ResizeEnabledPayload = byteArrayOf(0x01)
    private val ImportImageLaunchRequestPayload = byteArrayOf(0x03, 0x00)

    fun isReadyToJoinWifi(apState: ByteArray?): Boolean {
        val value = apStateValue(apState) ?: return false
        return value == 0x8001 || value == 0x8003
    }

    fun isApLaunchInProgress(apState: ByteArray?): Boolean =
        apStateValue(apState) == 0x8000

    fun shouldProceedToWifiAfterReadyWait(lastApState: ByteArray?): Boolean = false

    fun apStateHex(apState: ByteArray?): String =
        apStateValue(apState)?.let { "0x${it.toString(16)}" } ?: "none"

    private fun apStateValue(apState: ByteArray?): Int? {
        if (apState == null || apState.size < 2) return null
        return (apState[0].toInt() and 0xFF) or ((apState[1].toInt() and 0xFF) shl 8)
    }

    fun defaultPreferCompressedDownloads(): Boolean = true

    fun galleryActivationResizePayload(preferCompressedDownloads: Boolean): ByteArray =
        if (preferCompressedDownloads) ResizeEnabledPayload else ResizeDisabledPayload

    fun importImageLaunchRequestPayload(): ByteArray = ImportImageLaunchRequestPayload

    fun importImageLaunchRequestHex(): String = "0300"

    fun statusText(preferCompressedDownloads: Boolean): String =
        if (preferCompressedDownloads) {
            "当前模式：压缩 ~3M"
        } else {
            "当前模式：原图"
        }

    fun credentialReferenceDigest(rawCredential: String): String =
        "sha256:" + MessageDigest.getInstance("SHA-256")
            .digest(rawCredential.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun shouldFastHandoffAfterCommandWrites(): Boolean = false

    fun shouldActivelyDisconnectBluetoothBeforeWifi(): Boolean = true

    const val AP_READY_TIMEOUT_MS = 12_000L
    const val AP_READY_POLL_INTERVAL_MS = 250L
    const val AP_READY_READ_TIMEOUT_MS = 1_000L
    const val BLUETOOTH_RELEASE_DELAY_MS = 500L
}

package com.camtransfer.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class CameraVendorOfficialGalleryStartupOperation {
    SetFunctionMode,
    GetFunctionVersion,
    SetFunctionVersion,
    GetDualSlotStatus,
    GetLatestObjectInfo,
    GetExtensionThumb,
    GetSpecifiedObjectHandles,
}

internal class InvalidGalleryVersion(message: String) : IllegalArgumentException(message)

object CameraVendorOfficialGalleryStartupPolicy {
    /** Highest function version supported by this app, according to the XApp flow. */
    const val MAX_SUPPORTED_FUNCTION_VERSION = 3
    const val OPTIONAL_CONTEXT_PRIME_TIMEOUT_MS = 7_000

    fun initialObjectFormatMask(): Int = CameraVendorSearchMode.ALL_FORMATS

    fun expandedStillFormatMasks(): List<Int> =
        listOf(
            CameraVendorSearchMode.FORMAT_HEIF,
            CameraVendorSearchMode.FORMAT_RAW,
        )

    fun formatHintMasks(): List<Int> =
        listOf(
            CameraVendorSearchMode.FORMAT_JPEG,
            CameraVendorSearchMode.FORMAT_HEIF,
            CameraVendorSearchMode.FORMAT_RAW,
        )

    fun shouldReadCurrentObjectHandleSnapshotDuringBlockingStartup(): Boolean = false

    fun connectionStageOperations(): List<CameraVendorOfficialGalleryStartupOperation> =
        listOf(
            CameraVendorOfficialGalleryStartupOperation.SetFunctionMode,
            CameraVendorOfficialGalleryStartupOperation.GetFunctionVersion,
            CameraVendorOfficialGalleryStartupOperation.GetFunctionVersion,
            CameraVendorOfficialGalleryStartupOperation.SetFunctionVersion,
            CameraVendorOfficialGalleryStartupOperation.GetDualSlotStatus,
        )

    fun functionVersion(data: ByteArray): Int {
        if (data.size != 4) throw InvalidGalleryVersion("Invalid function version width: ${data.size}")
        return ByteBuffer.wrap(data, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
    }

    fun selectFunctionVersion(firstRead: Int, secondRead: Int): Int {
        if (firstRead != secondRead) {
            throw InvalidGalleryVersion("Function version reads disagree: first=$firstRead second=$secondRead")
        }
        if (firstRead !in 1..MAX_SUPPORTED_FUNCTION_VERSION) {
            throw InvalidGalleryVersion("Unsupported camera function version: $firstRead")
        }
        return firstRead
    }
}

package com.camtransfer.service.gallery

import android.content.Context
import com.camtransfer.model.CameraFile
import com.camtransfer.media.CameraMediaTransportFailurePolicy
import kotlinx.coroutines.CancellationException
import com.camtransfer.model.CameraFileFormatHint
import com.camtransfer.model.ObjectInfo
import com.camtransfer.model.TransferDownloadMode
import com.camtransfer.protocol.CameraVendorGalleryDiscoveryPolicy
import com.camtransfer.protocol.CameraVendorOfficialGalleryStartupPolicy
import com.camtransfer.protocol.PtpCommands
import com.camtransfer.protocol.PtpConnection
import com.camtransfer.protocol.PtpObjectFormat
import com.camtransfer.protocol.CameraVendorSearchMode
import com.camtransfer.service.CameraFileSource
import com.camtransfer.service.CameraThumbnail
import com.camtransfer.service.DiagnosticLog
import java.io.OutputStream

private const val TAG = "PtpCameraGallerySource"

class PtpCameraGallerySource(
    override val context: Context,
    private val connection: PtpConnection,
    private val commands: PtpCommands,
) : CameraFileSource {
    override suspend fun fastInitialFiles(): List<CameraFile> {
        val directory = checkNotNull(connection.directory) { "Camera catalog has not been loaded" }
        val handles = CameraVendorGalleryDiscoveryPolicy.initialPlaceholderHandles(directory.handles)
        if (handles.isEmpty()) return emptyList()
        val captureDatesByHandle = CameraVendorGalleryDiscoveryPolicy.captureDatesByHandle(
            specifiedHandles = directory.handles,
            countsByDate = directory.groups,
        )
        val formatHintsByHandle = formatHintsByHandle(directory.byFormat)
        DiagnosticLog.append(
            context,
            TAG,
            "Fast gallery placeholders count=${handles.size} dateGroups=${directory.groups.size} " +
                "datedPlaceholders=${captureDatesByHandle.size} formatHints=${formatHintsByHandle.size}",
        )
        return handles.map { handle ->
            CameraFile(
                placeholderObjectInfo(
                    handle = handle,
                    captureDate = captureDatesByHandle[handle].orEmpty(),
                ),
                formatHints = formatHintsByHandle[handle].orEmpty(),
            )
        }
    }

    override suspend fun getThumbnail(handle: Int): ByteArray {
        DiagnosticLog.append(context, TAG, "Get thumbnail handle=$handle")
        return commands.getThumb(handle)
    }

    override suspend fun getThumbnailWithInfo(handle: Int): CameraThumbnail {
        DiagnosticLog.append(context, TAG, "Get thumbnail handle=$handle")
        val thumbnail = commands.getThumbWithInfo(handle)
        val info = thumbnail.objectInfo
        DiagnosticLog.append(
            context,
            TAG,
            "Thumbnail info handle=$handle orientation=${info?.orientation?.toString() ?: "unknown"} " +
                "object=${info?.imagePixWidth ?: 0}x${info?.imagePixHeight ?: 0} " +
                "thumb=${info?.thumbPixWidth ?: 0}x${info?.thumbPixHeight ?: 0}",
        )
        return CameraThumbnail(
            data = thumbnail.data,
            file = info?.let(::CameraFile),
        )
    }

    override suspend fun resolveFile(handle: Int): CameraFile? {
        DiagnosticLog.append(context, TAG, "Resolve file metadata handle=$handle")
        return runCatching { CameraFile(commands.getObjectInfo(handle)) }
            .onSuccess { file ->
                DiagnosticLog.append(
                    context,
                    TAG,
                    "Resolved file metadata handle=$handle " +
                        "format=0x${file.info.format.toString(16)} label=${file.info.formatLabel} " +
                        "expected=${file.info.compressedSize}",
                )
            }
            .onFailure { error ->
                if (error is CancellationException || CameraMediaTransportFailurePolicy.isFatal(error)) throw error
                DiagnosticLog.append(context, TAG, "Resolve file metadata failed handle=$handle", error)
            }
            .getOrNull()
    }

    override suspend fun getPreviewImage(handle: Int): ByteArray {
        DiagnosticLog.append(context, TAG, "Get preview image handle=$handle")
        return commands.getPreviewImage(handle)
    }

    override suspend fun getFile(
        handle: Int,
        downloadMode: TransferDownloadMode,
    ): ByteArray {
        DiagnosticLog.append(context, TAG, "Get file handle=$handle mode=${downloadMode.name.lowercase()}")
        val expectedInfo = commands.getObjectInfo(handle)
        val expectedSize = expectedInfo.compressedSize
        val data = commands.getObject(
            handle = handle,
            expectedSize = expectedSize,
            downloadMode = downloadMode,
            objectInfo = expectedInfo,
        )
        DiagnosticLog.append(
            context,
            TAG,
            "File loaded handle=$handle bytes=${data.size} expected=$expectedSize mode=${downloadMode.name.lowercase()}",
        )
        return data
    }

    internal suspend fun checkedThumbnail(handle: Int, validate: (ObjectInfo) -> Unit): ByteArray =
        commands.getThumbWithInfo(handle, validate).data

    internal suspend fun checkedPreview(handle: Int, validate: (ObjectInfo) -> Unit): ByteArray =
        commands.getPreviewImage(handle, validate)

    internal suspend fun writeFile(
        handle: Int,
        downloadMode: TransferDownloadMode,
        output: OutputStream,
        validate: (ObjectInfo) -> Unit,
    ): Long {
        DiagnosticLog.append(context, TAG, "Stream file handle=$handle mode=${downloadMode.name.lowercase()}")
        val expectedInfo = commands.getObjectInfo(handle)
        validate(expectedInfo)
        val expectedSize = expectedInfo.compressedSize
        val bytes = commands.writeObjectToStream(
            handle = handle,
            expectedSize = expectedSize,
            downloadMode = downloadMode,
            objectInfo = expectedInfo,
            output = output,
        )
        DiagnosticLog.append(
            context,
            TAG,
            "File streamed handle=$handle bytes=$bytes expected=$expectedSize mode=${downloadMode.name.lowercase()}",
        )
        return bytes
    }

    override suspend fun disconnect() = Unit

    private fun formatHintsByHandle(handlesByMask: Map<Int, List<Int>>): Map<Int, Set<CameraFileFormatHint>> {
        if (handlesByMask.isEmpty()) return emptyMap()

        val hints = linkedMapOf<Int, MutableSet<CameraFileFormatHint>>()
        fun add(handles: Iterable<Int>, hint: CameraFileFormatHint) {
            handles.forEach { handle ->
                hints.getOrPut(handle) { linkedSetOf() }.add(hint)
            }
        }

        add(handlesByMask[CameraVendorSearchMode.FORMAT_JPEG].orEmpty(), CameraFileFormatHint.JPG)
        add(handlesByMask[CameraVendorSearchMode.FORMAT_MOV].orEmpty(), CameraFileFormatHint.VIDEO)
        add(handlesByMask[CameraVendorSearchMode.FORMAT_MP4].orEmpty(), CameraFileFormatHint.VIDEO)

        val baselineHandles = handlesByMask[CameraVendorOfficialGalleryStartupPolicy.initialObjectFormatMask()]
            .orEmpty()
            .toSet()
        val expandedStillHandles = listOfNotNull(
            handlesByMask[CameraVendorSearchMode.FORMAT_HEIF],
            handlesByMask[CameraVendorSearchMode.FORMAT_RAW],
        )
            .maxByOrNull { it.size }
            .orEmpty()
            .filterNot { it in baselineHandles }
        add(expandedStillHandles, CameraFileFormatHint.EXTENDED_STILL_CANDIDATE)

        return hints
    }

    private fun placeholderObjectInfo(handle: Int, captureDate: String = ""): ObjectInfo = ObjectInfo(
        handle = handle,
        storageId = 0,
        format = PtpObjectFormat.UNDEFINED,
        compressedSize = 0,
        thumbFormat = 0,
        thumbCompressedSize = 0,
        thumbPixWidth = 0,
        thumbPixHeight = 0,
        imagePixWidth = 0,
        imagePixHeight = 0,
        parentObject = 0,
        filename = "0x%08X".format(handle),
        captureDate = captureDate,
    )
}

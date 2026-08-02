package com.camtransfer.media

import com.camtransfer.runtime.CameraSessionIdentity
import java.util.UUID

enum class CameraMediaCommandOperation {
    QUERY_CATALOG,
    READ_OBJECT_INFO,
    READ_THUMBNAIL,
    READ_PREVIEW,
    WRITE_ORIGINAL,
    WRITE_COMPRESSED,
}

enum class PhysicalCleanupOutcome {
    DRAINED,
    CLOSED,
}

class CameraCommandContext internal constructor(
    val commandID: UUID,
    val session: CameraSessionIdentity,
    val operation: CameraMediaCommandOperation,
)

internal interface CameraTransportOperations {
    suspend fun queryCatalog(
        context: CameraCommandContext,
        query: CameraCatalogQuery,
    ): CameraCatalogSnapshot

    suspend fun readObjectInfo(
        context: CameraCommandContext,
        media: CameraMediaReference,
    ): CameraObjectDetails

    suspend fun readThumbnail(
        context: CameraCommandContext,
        media: CameraMediaReference,
    ): ByteArray

    suspend fun readPreview(
        context: CameraCommandContext,
        media: CameraMediaReference,
    ): ByteArray

    suspend fun writeOriginal(
        context: CameraCommandContext,
        media: CameraMediaReference,
        sink: CameraDownloadSink,
    ): Long

    suspend fun writeCompressed(
        context: CameraCommandContext,
        media: CameraMediaReference,
        sink: CameraDownloadSink,
    ): Long

    suspend fun drainCancelledCommand(context: CameraCommandContext): PhysicalCleanupOutcome

    suspend fun close(reason: String): PhysicalCleanupOutcome
}

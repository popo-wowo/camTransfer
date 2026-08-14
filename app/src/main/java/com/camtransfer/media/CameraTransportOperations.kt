package com.camtransfer.media

import com.camtransfer.runtime.CameraSessionIdentity
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedChannelException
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

data class CameraMediaTransportLoss(
    val identity: CameraSessionIdentity,
    val operation: CameraMediaCommandOperation,
    val causeKind: CameraMediaTransportCauseKind,
    val commandID: UUID,
    val cause: Throwable,
)

enum class CameraMediaTransportCauseKind {
    END_OF_STREAM,
    SOCKET_FAILURE,
    SOCKET_TIMEOUT,
    CLOSED_CHANNEL,
}

internal object CameraMediaTransportFailurePolicy {
    fun isFatal(error: Throwable): Boolean = causeKind(error) != null

    fun causeKind(error: Throwable): CameraMediaTransportCauseKind? {
        return generateSequence(error, Throwable::cause).mapNotNull { cause ->
            when (cause) {
                is EOFException -> CameraMediaTransportCauseKind.END_OF_STREAM
                is SocketTimeoutException -> CameraMediaTransportCauseKind.SOCKET_TIMEOUT
                is SocketException -> CameraMediaTransportCauseKind.SOCKET_FAILURE
                is ClosedChannelException -> CameraMediaTransportCauseKind.CLOSED_CHANNEL
                else -> null
            }
        }.firstOrNull()
    }
}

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

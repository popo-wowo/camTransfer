package com.camtransfer.media.wifi

import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraCatalogSnapshot
import com.camtransfer.media.CameraCommandContext
import com.camtransfer.media.CameraDownloadSink
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaDisplayMetadata
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.media.CameraTransportTelemetrySource
import com.camtransfer.media.PhysicalCleanupOutcome
import com.camtransfer.model.CameraFile
import com.camtransfer.model.TransferDownloadMode
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.connection.FujifilmInitialCatalogStrategyDispatcher
import com.camtransfer.runtime.connection.InitialCatalogStrategyID
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink

internal class VendorWifiTransportOperations(
    private val identity: CameraSessionIdentity,
    private val port: VendorWifiMediaPort,
    private val initialCatalogStrategy: InitialCatalogStrategyID = InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES,
    override val telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
    override val telemetryContextProvider: () -> CameraRuntimeTelemetryContext = {
        CameraRuntimeTelemetryContext(
            sessionID = CameraRuntimeCorrelationID.of(identity.sessionID.toString()),
            generation = identity.generation,
            executionState = CameraRuntimeExecutionState.GALLERY_READY,
        )
    },
) : CameraTransportOperations, CameraTransportTelemetrySource {
    override suspend fun queryCatalog(
        context: CameraCommandContext,
        query: CameraCatalogQuery,
    ): CameraCatalogSnapshot {
        requireContext(context)
        require(query.identity.belongsTo(identity)) {
            "catalog query belongs to a stale Wi-Fi session"
        }
        return FujifilmInitialCatalogStrategyDispatcher.query(initialCatalogStrategy) { _ ->
            port.loadCatalog()
            CameraCatalogSnapshot(
                identity = query.identity,
                media = port.fastInitialFiles().map(::mediaReference),
            )
        }
    }

    override suspend fun readObjectInfo(
        context: CameraCommandContext,
        media: CameraMediaReference,
    ): CameraObjectDetails {
        requireContext(context)
        val file = requireNotNull(port.resolveFile(ptpHandle(media))) {
            "camera object is no longer available"
        }
        val storage = media.locator.storageID
        require(file.info.handle == ptpHandle(media) &&
            (storage == 0L || storage == UINT32_MAX || storage == Integer.toUnsignedLong(file.info.storageId))
        ) { "ObjectInfo does not match the selected storage and handle" }
        return CameraObjectDetails(
            filename = file.info.filename,
            size = Integer.toUnsignedLong(file.info.compressedSize),
            format = file.info.format,
            captureDate = file.info.captureDate,
            formatHints = file.formatHints,
            displayMetadata = file.info.displayMetadata(),
        )
    }

    override suspend fun readThumbnail(
        context: CameraCommandContext,
        media: CameraMediaReference,
    ): ByteArray {
        requireContext(context)
        return port.readThumbnail(ptpHandle(media))
    }

    override suspend fun readPreview(
        context: CameraCommandContext,
        media: CameraMediaReference,
    ): ByteArray {
        requireContext(context)
        return port.readPreview(ptpHandle(media))
    }

    override suspend fun writeOriginal(
        context: CameraCommandContext,
        media: CameraMediaReference,
        sink: CameraDownloadSink,
    ): Long {
        requireContext(context)
        return port.writeFile(ptpHandle(media), TransferDownloadMode.ORIGINAL, sink)
    }

    override suspend fun writeCompressed(
        context: CameraCommandContext,
        media: CameraMediaReference,
        sink: CameraDownloadSink,
    ): Long {
        requireContext(context)
        return port.writeFile(ptpHandle(media), TransferDownloadMode.COMPRESSED, sink)
    }

    override suspend fun drainCancelledCommand(
        context: CameraCommandContext,
    ): PhysicalCleanupOutcome {
        requireContext(context)
        return port.drainCancelledCommand()
    }

    override suspend fun close(reason: String): PhysicalCleanupOutcome = port.close(reason)

    private fun mediaReference(file: CameraFile): CameraMediaReference {
        val info = file.info
        return CameraMediaReference(
            identity = CameraMediaIdentity(
                cameraID = identity.cameraID,
                storageIdentity = Integer.toUnsignedLong(info.storageId).toString(),
                persistentObjectUID = null,
                parentPathFingerprint = null,
                format = info.format,
                size = Integer.toUnsignedLong(info.compressedSize),
                captureDate = info.captureDate,
                filename = info.filename,
                strength = if (file.info.isPlaceholder()) {
                    CameraMediaIdentityStrength.SESSION_ONLY
                } else {
                    CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE
                },
            ),
            locator = CameraMediaLocator(
                sessionID = identity.sessionID,
                storageID = Integer.toUnsignedLong(info.storageId),
                objectHandle = Integer.toUnsignedLong(info.handle),
            ),
            formatHints = file.formatHints,
            metadataResolved = !info.isPlaceholder(),
            displayMetadata = info.displayMetadata(),
        )
    }

    private fun com.camtransfer.model.ObjectInfo.displayMetadata() = CameraMediaDisplayMetadata(
        orientation = orientation,
        imagePixelWidth = imagePixWidth,
        imagePixelHeight = imagePixHeight,
        thumbnailPixelWidth = thumbPixWidth,
        thumbnailPixelHeight = thumbPixHeight,
    )

    private fun com.camtransfer.model.ObjectInfo.isPlaceholder(): Boolean =
        format == com.camtransfer.protocol.PtpObjectFormat.UNDEFINED ||
            compressedSize == 0 ||
            filename.startsWith("0x", ignoreCase = true)

    private fun ptpHandle(media: CameraMediaReference): Int {
        val handle = media.locator.objectHandle
        require(handle in 0..UINT32_MAX) { "PTP object handle is outside uint32 range" }
        return handle.toUInt().toInt()
    }

    private fun requireContext(context: CameraCommandContext) {
        require(context.session == identity) {
            "camera command context does not belong to this Wi-Fi session"
        }
    }

    private companion object {
        const val UINT32_MAX = 0xFFFF_FFFFL
    }
}

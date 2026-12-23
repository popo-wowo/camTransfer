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
import com.camtransfer.model.ObjectInfo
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
        requireMatchingObject(media, file.info)
        return CameraObjectDetails(
            storageID = Integer.toUnsignedLong(file.info.storageId).takeIf { it in 1 until UINT32_MAX },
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
        return port.readThumbnail(ptpHandle(media)) { requireMatchingObject(media, it, rendition = true) }
    }

    override suspend fun readPreview(
        context: CameraCommandContext,
        media: CameraMediaReference,
    ): ByteArray {
        requireContext(context)
        return port.readPreview(ptpHandle(media)) { requireMatchingObject(media, it, rendition = true) }
    }

    override suspend fun writeOriginal(
        context: CameraCommandContext,
        media: CameraMediaReference,
        sink: CameraDownloadSink,
    ): Long {
        requireContext(context)
        return port.writeFile(ptpHandle(media), TransferDownloadMode.ORIGINAL, sink) { requireMatchingObject(media, it) }
    }

    override suspend fun writeCompressed(
        context: CameraCommandContext,
        media: CameraMediaReference,
        sink: CameraDownloadSink,
    ): Long {
        requireContext(context)
        return port.writeFile(ptpHandle(media), TransferDownloadMode.COMPRESSED, sink) { requireMatchingObject(media, it) }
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
        parentObject = parentObject,
        imagePixelWidth = imagePixWidth,
        imagePixelHeight = imagePixHeight,
        thumbnailPixelWidth = thumbPixWidth,
        thumbnailPixelHeight = thumbPixHeight,
    )

    private fun com.camtransfer.model.ObjectInfo.isPlaceholder(): Boolean =
        format == com.camtransfer.protocol.PtpObjectFormat.UNDEFINED ||
            compressedSize == 0 ||
            filename.startsWith("0x", ignoreCase = true)

    private fun requireMatchingObject(media: CameraMediaReference, info: ObjectInfo, rendition: Boolean = false) {
        val storage = media.knownStorageID
        require(info.handle == ptpHandle(media) &&
            (storage == null || storage == Integer.toUnsignedLong(info.storageId))
        ) { "ObjectInfo does not match the selected storage and handle" }
        if (media.metadataResolved) {
            val selected = media.identity
            require(selected.filename == info.filename &&
                (selected.captureDate.isBlank() || selected.captureDate == info.captureDate) &&
                (rendition || (selected.size == Integer.toUnsignedLong(info.compressedSize) && selected.format == info.format))
            ) { "Camera object changed since catalog resolution" }
        }
    }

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

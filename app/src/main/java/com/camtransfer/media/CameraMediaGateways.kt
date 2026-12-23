package com.camtransfer.media

import com.camtransfer.runtime.CameraSessionIdentity
import java.io.OutputStream

interface CatalogMediaGateway {
    val identity: CameraSessionIdentity
    val capabilities: CameraMediaCapabilities
    suspend fun queryCatalog(query: CameraCatalogQuery): CameraCatalogSnapshot
}

interface GalleryMediaGateway {
    val identity: CameraSessionIdentity
    suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails
    suspend fun readThumbnail(media: CameraMediaReference): ByteArray
    suspend fun readPreview(media: CameraMediaReference): ByteArray
}

interface DownloadMediaGateway {
    val identity: CameraSessionIdentity
    val capabilities: CameraMediaCapabilities
    suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails =
        error("download metadata hydration is not implemented")
    suspend fun writeOriginal(media: CameraMediaReference, sink: CameraDownloadSink): Long
    suspend fun writeCompressed(media: CameraMediaReference, sink: CameraDownloadSink): Long
}

interface CameraDownloadSink {
    suspend fun <T> withOutputStream(block: suspend (OutputStream) -> T): T
}

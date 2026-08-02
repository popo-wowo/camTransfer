package com.camtransfer.media.wifi

import com.camtransfer.media.ActiveCameraSession
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.protocol.PtpConnection
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.service.gallery.PtpCameraGallerySource

internal class VendorWifiPtpSession private constructor(
    val activeSession: ActiveCameraSession,
) {
    companion object {
        fun create(
            identity: CameraSessionIdentity,
            capabilities: CameraMediaCapabilities,
            port: VendorWifiMediaPort,
        ): VendorWifiPtpSession = VendorWifiPtpSession(
            ActiveCameraSession.create(
                identity = identity,
                capabilities = capabilities,
                operations = VendorWifiTransportOperations(identity, port),
            ),
        )

        fun create(
            identity: CameraSessionIdentity,
            capabilities: CameraMediaCapabilities,
            connection: PtpConnection,
            gallerySource: PtpCameraGallerySource,
            closeTransport: suspend (reason: String) -> Unit,
        ): VendorWifiPtpSession = create(
            identity = identity,
            capabilities = capabilities,
            port = PtpVendorWifiMediaPort(
                connection = connection,
                gallerySource = gallerySource,
                closeTransport = closeTransport,
            ),
        )
    }
}

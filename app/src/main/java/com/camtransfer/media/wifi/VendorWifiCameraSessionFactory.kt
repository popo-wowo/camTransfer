package com.camtransfer.media.wifi

import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraTransportOperations
import com.camtransfer.protocol.PtpConnection
import com.camtransfer.runtime.CameraSessionFactory
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraSessionOpenContext
import com.camtransfer.runtime.PendingCameraSession
import com.camtransfer.service.connection.CameraGalleryConnectionCoordinator
import com.camtransfer.service.gallery.PtpCameraGallerySource

internal class VendorWifiCameraSessionFactory(
    private val openTransport: suspend (CameraSessionOpenContext) -> Unit,
    private val currentCameraID: () -> String?,
    private val operationsFactory: (CameraSessionIdentity) -> CameraTransportOperations,
) : CameraSessionFactory {
    override suspend fun open(context: CameraSessionOpenContext): PendingCameraSession {
        openTransport(context)
        val cameraID = requireNotNull(currentCameraID()) {
            "camera identity disappeared after Wi-Fi media transport opened"
        }
        context.requireCurrentCallback(cameraID)
        return PendingCameraSession(
            cameraID = cameraID,
            capabilities = CameraMediaCapabilities.wifiPtpDefaults(),
            operations = operationsFactory(context.identity),
        )
    }

    companion object {
        fun production(
            coordinator: CameraGalleryConnectionCoordinator,
            connection: PtpConnection,
            gallerySource: PtpCameraGallerySource,
            currentCameraID: () -> String?,
            closeTransport: suspend (reason: String) -> Unit,
        ): VendorWifiCameraSessionFactory = VendorWifiCameraSessionFactory(
            openTransport = { coordinator.openMediaSession() },
            currentCameraID = currentCameraID,
            operationsFactory = { identity ->
                VendorWifiTransportOperations(
                    identity = identity,
                    port = PtpVendorWifiMediaPort(
                        connection = connection,
                        gallerySource = gallerySource,
                        closeTransport = closeTransport,
                    ),
                )
            },
        )
    }
}

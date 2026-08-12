package com.camtransfer.media.wifi

import com.camtransfer.protocol.PtpConnection
import com.camtransfer.runtime.CameraConnectionOrchestratorContract
import com.camtransfer.runtime.CameraSessionFactory
import com.camtransfer.runtime.CameraSessionOpenContext
import com.camtransfer.service.connection.CameraGalleryConnectionCoordinator
import com.camtransfer.service.gallery.PtpCameraGallerySource

internal class VendorWifiCameraSessionFactory(
    private val orchestratorFactory: (CameraSessionOpenContext) -> CameraConnectionOrchestratorContract,
) : CameraSessionFactory {
    override fun createOrchestrator(context: CameraSessionOpenContext): CameraConnectionOrchestratorContract =
        orchestratorFactory(context)

    companion object {
        @Suppress("UNUSED_PARAMETER")
        fun production(
            coordinator: CameraGalleryConnectionCoordinator,
            connection: PtpConnection,
            gallerySource: PtpCameraGallerySource,
            currentCameraID: () -> String?,
            closeTransport: suspend (reason: String) -> Unit,
        ): VendorWifiCameraSessionFactory = VendorWifiCameraSessionFactory {
            CameraConnectionOrchestratorContract {
                error("production FujifilmProtocolEngine adapter is not installed")
            }
        }
    }
}

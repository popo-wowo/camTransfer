package com.camtransfer.service.connection

import com.camtransfer.service.CameraConnectionStep
import com.camtransfer.service.CameraVendorOfficialGalleryConnectionAdapter

class CameraGalleryConnectionService(
    private val onStepStarted: (CameraConnectionStep) -> Unit = {},
    private val onStepConfirmed: (CameraConnectionStep, elapsedMs: Long) -> Unit = { _, _ -> },
) {
    private val adapter = CameraVendorOfficialGalleryConnectionAdapter(
        onStepStarted = onStepStarted,
        onStepConfirmed = onStepConfirmed,
    )

    suspend fun connect(
        reconnectPairedBle: ReconnectPairedBleStep,
        transferAuthorization: TransferAuthorizationStep,
        activateCameraWifi: ActivateCameraWifiStep,
        waitCameraWifiReady: WaitCameraWifiReadyStep,
        joinCameraWifi: JoinCameraWifiStep,
        connectPtp: ConnectPtpStep,
        confirmGalleryMode: ConfirmGalleryModeStep,
        loadGallery: LoadGalleryStep,
    ) {
        connectTransport(
            reconnectPairedBle = reconnectPairedBle,
            transferAuthorization = transferAuthorization,
            activateCameraWifi = activateCameraWifi,
            waitCameraWifiReady = waitCameraWifiReady,
            joinCameraWifi = joinCameraWifi,
            connectPtp = connectPtp,
            confirmGalleryMode = confirmGalleryMode,
        )
        loadGallery(loadGallery)
    }

    suspend fun connectTransport(
        reconnectPairedBle: ReconnectPairedBleStep,
        transferAuthorization: TransferAuthorizationStep,
        activateCameraWifi: ActivateCameraWifiStep,
        waitCameraWifiReady: WaitCameraWifiReadyStep,
        joinCameraWifi: JoinCameraWifiStep,
        connectPtp: ConnectPtpStep,
        confirmGalleryMode: ConfirmGalleryModeStep,
    ) {
        runSteps(
            listOf(
                reconnectPairedBle,
                transferAuthorization,
                activateCameraWifi,
                waitCameraWifiReady,
                joinCameraWifi,
                connectPtp,
                confirmGalleryMode,
            ),
        )
    }

    suspend fun loadGallery(loadGallery: LoadGalleryStep) {
        runSteps(listOf(loadGallery))
    }

    private suspend fun runSteps(
        runners: List<CameraGalleryConnectionStepRunner<Unit, Unit>>,
    ) {
        for (runner in runners) {
            adapter.confirmStep(runner.step) {
                runner.run(Unit)
            }
        }
    }
}

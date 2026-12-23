package com.camtransfer.viewmodel

import com.camtransfer.service.CameraConnectionStep

enum class CameraConnectionRetryTarget {
    PairingConfirmation,
    WifiHandoffWithoutBle,
    ExistingPtpProbe,
    PairingScan,
    PairingModeConfirmation,
    GalleryEntryWithBle,
    SystemBluetoothSettings,
}

internal object CameraConnectionRetryPolicy {
    fun targetForStep(step: CameraConnectionStep?): CameraConnectionRetryTarget = when (step) {
        CameraConnectionStep.PairingConfirmation -> CameraConnectionRetryTarget.PairingConfirmation
        CameraConnectionStep.JoinCameraWifi -> CameraConnectionRetryTarget.WifiHandoffWithoutBle
        CameraConnectionStep.ConnectPtp -> CameraConnectionRetryTarget.GalleryEntryWithBle
        CameraConnectionStep.RegistrationConsistencyCheck,
        -> CameraConnectionRetryTarget.SystemBluetoothSettings
        CameraConnectionStep.StaleBondCheck,
        CameraConnectionStep.BleScan,
        CameraConnectionStep.BleHandshake,
        CameraConnectionStep.EnvironmentCheck,
        null,
        -> CameraConnectionRetryTarget.PairingScan
        CameraConnectionStep.CameraPairingMode -> CameraConnectionRetryTarget.PairingModeConfirmation
        CameraConnectionStep.ConfirmGalleryMode,
        CameraConnectionStep.ReconnectPairedBle,
        CameraConnectionStep.TransferAuthorization,
        CameraConnectionStep.ActivateCameraWifi,
        CameraConnectionStep.WaitCameraWifiReady,
        CameraConnectionStep.ExistingPtpProbe,
        CameraConnectionStep.SavePairing,
        -> CameraConnectionRetryTarget.GalleryEntryWithBle
    }
}

internal object CameraConnectionEntryPolicy {
    fun quickDownloadCameraID(
        clickedCameraID: String,
        @Suppress("UNUSED_PARAMETER") selectedCameraID: String?,
    ): String {
        require(clickedCameraID.isNotBlank()) { "clickedCameraID must not be blank" }
        return clickedCameraID
    }

    fun shouldProbeExistingPtpBeforeBle(
        state: ConnectionState,
        hasRememberedPairing: Boolean,
    ): Boolean = false
}

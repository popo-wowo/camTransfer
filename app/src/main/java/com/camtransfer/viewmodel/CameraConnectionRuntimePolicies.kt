package com.camtransfer.viewmodel

import com.camtransfer.service.CameraConnectionStep

enum class CameraConnectionRetryTarget {
    PairingConfirmation,
    WifiHandoffWithoutBle,
    ExistingPtpProbe,
    PairingScan,
    PairingModeConfirmation,
    GalleryEntryWithBle,
    ResetConnection,
}

internal object CameraConnectionRetryPolicy {
    fun targetForStep(step: CameraConnectionStep?): CameraConnectionRetryTarget = when (step) {
        CameraConnectionStep.PairingConfirmation -> CameraConnectionRetryTarget.PairingConfirmation
        CameraConnectionStep.JoinCameraWifi -> CameraConnectionRetryTarget.WifiHandoffWithoutBle
        CameraConnectionStep.LoadGallery -> CameraConnectionRetryTarget.GalleryEntryWithBle
        CameraConnectionStep.ConnectPtp,
        CameraConnectionStep.RegistrationConsistencyCheck,
        -> CameraConnectionRetryTarget.ResetConnection
        CameraConnectionStep.StaleBondCheck,
        CameraConnectionStep.BleScan,
        CameraConnectionStep.BleHandshake,
        CameraConnectionStep.EnvironmentCheck,
        null,
        -> CameraConnectionRetryTarget.PairingScan
        CameraConnectionStep.CameraPairingMode -> CameraConnectionRetryTarget.PairingModeConfirmation
        else -> CameraConnectionRetryTarget.GalleryEntryWithBle
    }
}

internal object CameraConnectionEntryPolicy {
    fun shouldProbeExistingPtpBeforeBle(
        state: ConnectionState,
        hasRememberedPairing: Boolean,
    ): Boolean = false
}

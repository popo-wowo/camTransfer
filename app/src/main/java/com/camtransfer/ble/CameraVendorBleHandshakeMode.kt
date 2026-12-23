package com.camtransfer.ble

import com.camtransfer.runtime.connection.CameraPairingAuthorizationFact

enum class CameraVendorBleHandshakeMode(
    val shouldRunPairingHandshake: Boolean,
) {
    Pairing(shouldRunPairingHandshake = true),
    RememberedGallery(shouldRunPairingHandshake = false),
    RememberedGalleryAuthorizationRequired(shouldRunPairingHandshake = true),
    ;

    companion object {
        fun forRememberedGallery(
            authorization: CameraPairingAuthorizationFact?,
        ): CameraVendorBleHandshakeMode = if (authorization == CameraPairingAuthorizationFact.REQUIRED) {
            RememberedGalleryAuthorizationRequired
        } else {
            RememberedGallery
        }
    }
}

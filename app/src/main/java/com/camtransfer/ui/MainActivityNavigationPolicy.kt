package com.camtransfer.ui

import com.camtransfer.runtime.CameraRuntimeNavigationDestination
import com.camtransfer.runtime.CameraRuntimeNavigationEffect

enum class MainActivityDestination {
    CONNECT,
    GALLERY,
}

object MainActivityNavigationPolicy {
    fun destinationFor(destination: CameraRuntimeNavigationDestination): MainActivityDestination =
        when (destination) {
            CameraRuntimeNavigationDestination.Home -> MainActivityDestination.CONNECT
            CameraRuntimeNavigationDestination.Gallery -> MainActivityDestination.GALLERY
        }

    fun shouldRoute(
        effect: CameraRuntimeNavigationEffect,
        acknowledgedEffectID: Long,
    ): Boolean = effect.effectID > acknowledgedEffectID
}

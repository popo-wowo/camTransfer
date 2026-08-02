package com.camtransfer.runtime.service

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class CameraRuntimeServiceController(
    context: Context,
) {
    private val appContext = context.applicationContext

    fun ensureStarted() {
        ContextCompat.startForegroundService(
            appContext,
            Intent(appContext, CameraRuntimeService::class.java)
                .setAction(CameraRuntimeService.ACTION_ENSURE_STARTED),
        )
    }

    fun stopIfIdle() {
        appContext.startService(
            Intent(appContext, CameraRuntimeService::class.java)
                .setAction(CameraRuntimeService.ACTION_STOP_IF_IDLE),
        )
    }
}

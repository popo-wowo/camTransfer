package com.camtransfer.runtime.service

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ResultReceiver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

class CameraRuntimeServiceController(
    context: Context,
) {
    private val appContext = context.applicationContext

    /** Android accepting a start request does not guarantee startForeground() succeeded. */
    fun ensureCameraForegroundStarted(): Deferred<Boolean> {
        val ready = CompletableDeferred<Boolean>()
        val receiver = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                ready.complete(resultCode == PROMOTED)
            }
        }
        try {
            val component = appContext.startForegroundService(
                Intent(appContext, CameraRuntimeService::class.java)
                    .setAction(CameraRuntimeService.ACTION_ENSURE_CAMERA_FOREGROUND)
                    .putExtra(EXTRA_RESULT, receiver),
            )
            if (component == null) ready.complete(false)
        } catch (_: SecurityException) {
            ready.complete(false)
        } catch (_: IllegalStateException) {
            // Includes ForegroundServiceStartNotAllowedException on API 31+.
            ready.complete(false)
        }
        return ready
    }

    fun stopIfIdle() {
        try {
            appContext.startService(
                Intent(appContext, CameraRuntimeService::class.java)
                    .setAction(CameraRuntimeService.ACTION_STOP_IF_IDLE),
            )
        } catch (_: IllegalStateException) {
            // An already bound service also reevaluates its snapshot on unbind.
        } catch (_: SecurityException) {
            // A background cleanup rejection must not replace the command result.
        }
    }

    internal companion object {
        private const val EXTRA_RESULT = "com.camtransfer.runtime.FOREGROUND_RESULT"
        private const val PROMOTED = 1

        fun acknowledge(intent: Intent, promoted: Boolean) {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<ResultReceiver>(EXTRA_RESULT)?.send(if (promoted) PROMOTED else 0, null)
        }
    }
}

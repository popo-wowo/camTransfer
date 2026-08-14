package com.camtransfer.runtime.service

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CameraRuntimeServiceControllerTest {
    @Test
    fun cameraEntryStartsTheForegroundServiceWithTheCameraOnlyAction() {
        val context = RecordingContext(ApplicationProvider.getApplicationContext())

        CameraRuntimeServiceController(context).ensureCameraForegroundStarted()

        assertEquals(1, context.foregroundStarts)
        assertEquals(0, context.ordinaryStarts)
        assertEquals(CameraRuntimeService::class.java.name, context.startedIntent?.component?.className)
        assertEquals(CameraRuntimeService.ACTION_ENSURE_CAMERA_FOREGROUND, context.startedIntent?.action)
    }

    @Test
    fun idleReevaluationUsesASeparateOrdinaryServiceAction() {
        val context = RecordingContext(ApplicationProvider.getApplicationContext())

        CameraRuntimeServiceController(context).stopIfIdle()

        assertEquals(0, context.foregroundStarts)
        assertEquals(1, context.ordinaryStarts)
        assertEquals(CameraRuntimeService::class.java.name, context.startedIntent?.component?.className)
        assertEquals(CameraRuntimeService.ACTION_STOP_IF_IDLE, context.startedIntent?.action)
    }

    @Test
    fun foregroundLocalRecoveryBindingUsesBindAutoCreateWithoutStartingAnyService() {
        val context = RecordingContext(ApplicationProvider.getApplicationContext())
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: android.os.IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }

        assertEquals(true, CameraRuntimeServiceBinding(context).bind(connection))

        assertEquals(Context.BIND_AUTO_CREATE, context.bindFlags)
        assertEquals(CameraRuntimeService::class.java.name, context.boundIntent?.component?.className)
        assertEquals(0, context.foregroundStarts)
        assertEquals(0, context.ordinaryStarts)
    }

    private class RecordingContext(base: Context) : ContextWrapper(base) {
        var foregroundStarts = 0
        var ordinaryStarts = 0
        var bindFlags: Int? = null
        var boundIntent: Intent? = null
        var startedIntent: Intent? = null

        override fun getApplicationContext(): Context = this

        override fun startForegroundService(service: Intent): ComponentName? {
            foregroundStarts += 1
            startedIntent = service
            return service.component
        }

        override fun startService(service: Intent): ComponentName? {
            ordinaryStarts += 1
            startedIntent = service
            return service.component
        }

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            boundIntent = service
            bindFlags = flags
            return true
        }
    }
}

package com.camtransfer.runtime.service

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import kotlinx.coroutines.runBlocking
import com.camtransfer.runtime.CameraRuntimeCommand
import com.camtransfer.runtime.CameraRuntimeCommandResult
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

    @Test
    fun acceptedStartStillNeedsAnExplicitServiceAcknowledgement() = runBlocking {
        val context = RecordingContext(ApplicationProvider.getApplicationContext())
        val controller = CameraRuntimeServiceController(context)
        val rejected = controller.ensureCameraForegroundStarted()
        assertFalse(rejected.isCompleted)
        val previous = requireNotNull(context.startedIntent)
        CameraRuntimeServiceController.acknowledge(previous, false)
        assertFalse(rejected.await())
        val admitted = controller.ensureCameraForegroundStarted()
        CameraRuntimeServiceController.acknowledge(previous, true)
        assertFalse(admitted.isCompleted)
        CameraRuntimeServiceController.acknowledge(requireNotNull(context.startedIntent), true)
        assertTrue(admitted.await())
    }

    @Test
    fun deniedBackgroundStartOrRevokedPermissionNeverProducesAnAdmission() = runBlocking {
        val context = RecordingContext(ApplicationProvider.getApplicationContext())
        val controller = CameraRuntimeServiceController(context)
        listOf(IllegalStateException("background"), SecurityException("revoked")).forEach { error ->
            context.failure = error
            assertFalse(controller.ensureCameraForegroundStarted().await())
            controller.stopIfIdle()
        }
        assertEquals(2, context.foregroundStarts)
        assertEquals(2, context.ordinaryStarts)
        assertEquals(null, context.boundIntent)
    }

    @Test
    fun commandWithRevokedCameraPermissionCannotReachServiceOrRuntime() = runBlocking {
        val context = RecordingContext(ApplicationProvider.getApplicationContext())
        context.denied = true
        val client = CameraRuntimeClient(context)
        try {
            val result = client.send(CameraRuntimeCommand.Connect("camera"), "request", "connect")
            assertTrue(result is CameraRuntimeCommandResult.Failed)
            assertEquals(CameraRuntimeAccessIssue.CAMERA_PERMISSION, client.accessIssue.value)
            assertEquals(null, context.boundIntent)
            assertEquals(0, context.foregroundStarts)
            client.dismissAccessIssue()
            assertEquals(null, client.accessIssue.value)
        } finally {
            client.close()
        }
        assertEquals(0, context.ordinaryStarts)
    }

    @Test
    fun rejectedBindingDoesNotLeavePendingWaiters() = runBlocking {
        val context = RecordingContext(ApplicationProvider.getApplicationContext())
        context.rejectBinding = true
        val client = CameraRuntimeClient(context)
        try {
            assertFalse(client.bind())
            assertFalse(client.bind())
            assertEquals(2, context.bindCount)
            assertEquals(CameraRuntimeAccessIssue.SERVICE_UNAVAILABLE, client.accessIssue.value)
            assertEquals(0, context.foregroundStarts)
        } finally {
            client.close()
        }
    }

    private class RecordingContext(base: Context) : ContextWrapper(base) {
        var failure: RuntimeException? = null
        var denied = false
        var rejectBinding = false
        var bindCount = 0
        var foregroundStarts = 0
        var ordinaryStarts = 0
        var bindFlags: Int? = null
        var boundIntent: Intent? = null
        var startedIntent: Intent? = null

        override fun getApplicationContext(): Context = this

        override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
            if (denied) android.content.pm.PackageManager.PERMISSION_DENIED
            else android.content.pm.PackageManager.PERMISSION_GRANTED

        override fun startForegroundService(service: Intent): ComponentName? {
            foregroundStarts += 1
            failure?.let { throw it }
            startedIntent = service
            return service.component
        }

        override fun startService(service: Intent): ComponentName? {
            ordinaryStarts += 1
            failure?.let { throw it }
            startedIntent = service
            return service.component
        }

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            bindCount++
            if (rejectBinding) throw SecurityException("denied")
            boundIntent = service
            bindFlags = flags
            return true
        }
    }
}

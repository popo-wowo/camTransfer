package com.camtransfer.media.wifi

import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.runtime.CameraConnectionOrchestratorContract
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraSessionOpenContext
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.connection.PreparedCameraSession
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class VendorWifiCameraSessionFactoryTest {

    @Test
    fun createsAndInvokesOnlyTheInjectedOrchestratorContract() = runBlocking {
        val events = mutableListOf<String>()
        val identity = identity(generation = 3)
        val prepared = PreparedCameraSession.forTesting { }
        val factory = VendorWifiCameraSessionFactory(
            orchestratorFactory = { context ->
                events += "create:${context.identity.sessionID}"
                CameraConnectionOrchestratorContract {
                    events += "connect"
                    prepared
                }
            },
        )

        val actual = factory.createOrchestrator(context(identity, currentGeneration = 3)).connect()

        assertSame(prepared, actual)
        assertEquals(listOf("create:${identity.sessionID}", "connect"), events)
    }

    @Test
    fun factoryDoesNotOpenTransportOrLoadCatalogBeforeOrchestratorConnect() {
        var orchestratorCreated = false
        val identity = identity(generation = 7)
        val factory = VendorWifiCameraSessionFactory(
            orchestratorFactory = {
                orchestratorCreated = true
                CameraConnectionOrchestratorContract {
                    PreparedCameraSession.forTesting { }
                }
            },
        )

        factory.createOrchestrator(context(identity, currentGeneration = 7))

        assertEquals(true, orchestratorCreated)
    }

    private fun context(
        identity: CameraSessionIdentity,
        currentGeneration: Long,
    ): CameraSessionOpenContext = CameraSessionOpenContext(
        expectedCameraID = identity.cameraID,
        identity = identity,
        currentGeneration = { currentGeneration },
        connectionExecutionObserver = { _, _ -> },
    )

    private fun identity(generation: Long) = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = "camera-a",
        transport = CameraTransportKind.WIFI_PTP,
        generation = generation,
    )
}

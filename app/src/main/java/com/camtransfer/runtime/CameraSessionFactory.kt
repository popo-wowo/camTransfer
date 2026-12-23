package com.camtransfer.runtime

import com.camtransfer.runtime.connection.PreparedCameraSession
import com.camtransfer.runtime.connection.CameraConnectionExecutionSnapshot
import java.util.UUID

fun interface CameraSessionFactory {
    fun createOrchestrator(context: CameraSessionOpenContext): CameraConnectionOrchestratorContract
}

fun interface CameraConnectionOrchestratorContract {
    suspend fun connect(): PreparedCameraSession
}

class CameraSessionOpenContext internal constructor(
    val expectedCameraID: String,
    val identity: CameraSessionIdentity,
    private val currentGeneration: () -> Long,
    private val connectionExecutionObserver: (CameraSessionIdentity, CameraConnectionExecutionSnapshot) -> Unit,
) {
    fun acceptsCallback(cameraID: String): Boolean =
        cameraID == expectedCameraID && currentGeneration() == identity.generation

    fun requireCurrentCallback(cameraID: String) {
        if (cameraID != expectedCameraID) {
            throw UnexpectedCameraIdentityException(expectedCameraID, cameraID)
        }
        check(currentGeneration() == identity.generation) {
            "camera callback belongs to stale session generation ${identity.generation}"
        }
    }

    fun publishConnectionExecution(execution: CameraConnectionExecutionSnapshot) {
        if (!acceptsCallback(expectedCameraID)) return
        if (execution.connectionSessionID != identity.sessionID || execution.generation != identity.generation) return
        connectionExecutionObserver(identity, execution)
    }
}

class UnexpectedCameraIdentityException(
    expectedCameraID: String,
    actualCameraID: String,
) : IllegalStateException(
    "connected camera identity does not match request: expected=$expectedCameraID actual=$actualCameraID",
)

internal fun newSessionIdentity(
    cameraID: String,
    transport: CameraTransportKind,
    generation: Long,
    sessionID: UUID,
): CameraSessionIdentity = CameraSessionIdentity(
    sessionID = sessionID,
    cameraID = cameraID,
    transport = transport,
    generation = generation,
)

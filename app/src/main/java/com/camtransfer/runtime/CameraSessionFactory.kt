package com.camtransfer.runtime

import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraTransportOperations
import java.util.UUID

fun interface CameraSessionFactory {
    suspend fun open(context: CameraSessionOpenContext): PendingCameraSession
}

class CameraSessionOpenContext internal constructor(
    val expectedCameraID: String,
    val identity: CameraSessionIdentity,
    private val currentGeneration: () -> Long,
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
}

class PendingCameraSession internal constructor(
    val cameraID: String,
    val capabilities: CameraMediaCapabilities,
    internal val operations: CameraTransportOperations,
)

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

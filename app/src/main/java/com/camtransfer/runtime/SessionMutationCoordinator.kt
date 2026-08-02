package com.camtransfer.runtime

import com.camtransfer.media.ActiveCameraSession
import com.camtransfer.media.PhysicalCleanupOutcome
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

fun interface ActiveSessionChildren {
    suspend fun cancelAndJoin(identity: CameraSessionIdentity)

    companion object {
        val None = ActiveSessionChildren { }
    }
}

class SessionMutationCoordinator(
    private val sessionFactory: CameraSessionFactory,
    children: ActiveSessionChildren = ActiveSessionChildren.None,
    private val sessionIDFactory: () -> UUID = UUID::randomUUID,
) {
    private val mutationMutex = Mutex()
    private val generation = AtomicLong(0)
    @Volatile
    private var children: ActiveSessionChildren = children

    @Volatile
    private var activeSession: ActiveCameraSession? = null
    private var lastTermination: PhysicalCleanupOutcome = PhysicalCleanupOutcome.CLOSED

    fun currentSession(): ActiveCameraSession? = activeSession

    internal fun installChildrenOwner(owner: ActiveSessionChildren) {
        check(activeSession == null) { "session children owner must be installed before connecting" }
        children = owner
    }

    fun isCurrent(identity: CameraSessionIdentity): Boolean =
        generation.get() == identity.generation && activeSession?.identity == identity

    suspend fun connect(
        expectedCameraID: String,
        transport: CameraTransportKind,
    ): ActiveCameraSession = mutationMutex.withLock {
        require(expectedCameraID.isNotBlank()) { "expected camera identity must not be blank" }
        val nextGeneration = generation.incrementAndGet()
        terminateActiveSession("replace-session")
        val identity = newSessionIdentity(
            cameraID = expectedCameraID,
            transport = transport,
            generation = nextGeneration,
            sessionID = sessionIDFactory(),
        )
        val context = CameraSessionOpenContext(
            expectedCameraID = expectedCameraID,
            identity = identity,
            currentGeneration = generation::get,
        )

        var pending: PendingCameraSession? = null
        try {
            pending = sessionFactory.open(context)
            context.requireCurrentCallback(pending.cameraID)
            val installed = ActiveCameraSession.create(
                identity = identity,
                capabilities = pending.capabilities,
                operations = pending.operations,
            )
            check(activeSession == null) { "active camera session must be installed atomically" }
            activeSession = installed
            installed
        } catch (error: Throwable) {
            generation.compareAndSet(nextGeneration, nextGeneration + 1)
            activeSession = null
            pending?.let { failed ->
                withContext(NonCancellable) {
                    ActiveCameraSession.create(
                        identity = identity,
                        capabilities = failed.capabilities,
                        operations = failed.operations,
                    ).close("session-open-failed")
                }
            }
            throw error
        }
    }

    suspend fun disconnect(reason: String): PhysicalCleanupOutcome = mutationMutex.withLock {
        generation.incrementAndGet()
        terminateActiveSession(reason)
    }

    private suspend fun terminateActiveSession(reason: String): PhysicalCleanupOutcome {
        val session = activeSession ?: return lastTermination
        children.cancelAndJoin(session.identity)
        val outcome = session.close(reason)
        if (activeSession === session) activeSession = null
        lastTermination = outcome
        return outcome
    }
}

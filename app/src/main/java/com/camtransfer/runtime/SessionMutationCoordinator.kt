package com.camtransfer.runtime

import com.camtransfer.media.ActiveCameraSession
import com.camtransfer.media.ActiveSessionInstallProbe
import com.camtransfer.media.PhysicalCleanupOutcome
import com.camtransfer.media.CameraMediaTransportLoss
import com.camtransfer.runtime.connection.PreparedCameraSession
import com.camtransfer.runtime.connection.CameraConnectionExecutionSnapshot
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

fun interface ActiveSessionChildren {
    suspend fun cancelAndJoin(identity: CameraSessionIdentity)

    suspend fun notifyTransportLost(loss: CameraMediaTransportLoss) = Unit

    companion object {
        val None = ActiveSessionChildren { }
    }
}

class SessionMutationCoordinator private constructor(
    private val sessionFactory: CameraSessionFactory,
    children: ActiveSessionChildren,
    private val sessionIDFactory: () -> UUID = UUID::randomUUID,
    private val activeSessionInstallProbe: ActiveSessionInstallProbe,
) {
    private val mutationMutex = Mutex()
    private val generation = AtomicLong(0)
    @Volatile
    private var children: ActiveSessionChildren = children

    @Volatile
    private var activeSession: ActiveCameraSession? = null
    private var lastTermination: PhysicalCleanupOutcome = PhysicalCleanupOutcome.CLOSED

    constructor(
        sessionFactory: CameraSessionFactory,
        children: ActiveSessionChildren = ActiveSessionChildren.None,
        sessionIDFactory: () -> UUID = UUID::randomUUID,
    ) : this(sessionFactory, children, sessionIDFactory, ActiveSessionInstallProbe.None)

    fun currentSession(): ActiveCameraSession? = activeSession

    internal fun installChildrenOwner(owner: ActiveSessionChildren) {
        check(activeSession == null) { "session children owner must be installed before connecting" }
        children = owner
    }

    fun isCurrent(identity: CameraSessionIdentity): Boolean =
        generation.get() == identity.generation && activeSession?.identity == identity

    fun invalidateFence() {
        generation.incrementAndGet()
    }

    suspend fun connect(
        expectedCameraID: String,
        transport: CameraTransportKind,
        connectionExecutionObserver: (CameraSessionIdentity, CameraConnectionExecutionSnapshot) -> Unit = { _, _ -> },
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
            connectionExecutionObserver = connectionExecutionObserver,
        )

        var prepared: PreparedCameraSession? = null
        try {
            prepared = sessionFactory.createOrchestrator(context).connect()
            context.requireCurrentCallback(prepared.identity.cameraID)
            check(prepared.identity == identity) {
                "prepared camera session identity does not match connection mutation"
            }
            val installed = ActiveCameraSession.create(
                prepared,
                activeSessionInstallProbe,
                children::notifyTransportLost,
            )
            check(activeSession == null) { "active camera session must be installed atomically" }
            activeSession = installed
            prepared = null
            installed
        } catch (error: Throwable) {
            generation.compareAndSet(nextGeneration, nextGeneration + 1)
            activeSession = null
            prepared?.let { failed ->
                try {
                    withContext(NonCancellable) {
                        failed.close("session-open-failed")
                    }
                } catch (cleanupFailure: Throwable) {
                    error.addSuppressed(cleanupFailure)
                }
            }
            throw error
        }
    }

    suspend fun disconnect(reason: String): PhysicalCleanupOutcome = mutationMutex.withLock {
        generation.incrementAndGet()
        terminateActiveSession(reason)
    }

    suspend fun terminateTransportLoss(
        identity: CameraSessionIdentity,
        reason: String,
        afterFenceInvalidated: suspend () -> Unit,
    ): PhysicalCleanupOutcome = mutationMutex.withLock {
        val session = activeSession?.takeIf { it.identity == identity } ?: return@withLock lastTermination
        generation.incrementAndGet()
        try {
            var terminationFailure: Throwable? = null
            var outcome: PhysicalCleanupOutcome? = null
            try {
                afterFenceInvalidated()
            } catch (publicationFailure: Throwable) {
                terminationFailure = publicationFailure
            }
            try {
                outcome = session.closeAfterTransportLoss(reason)
            } catch (failure: Throwable) {
                if (terminationFailure == null) terminationFailure = failure
                else terminationFailure.addSuppressed(failure)
            }
            try {
                children.cancelAndJoin(session.identity)
            } catch (childrenFailure: Throwable) {
                if (terminationFailure == null) terminationFailure = childrenFailure
                else terminationFailure.addSuppressed(childrenFailure)
            }
            terminationFailure?.let { throw it }
            requireNotNull(outcome).also { lastTermination = it }
        } finally {
            if (activeSession === session) activeSession = null
        }
    }

    private suspend fun terminateActiveSession(reason: String): PhysicalCleanupOutcome {
        val session = activeSession ?: return lastTermination
        try {
            var childFailure: Throwable? = null
            try {
                children.cancelAndJoin(session.identity)
            } catch (failure: Throwable) {
                childFailure = failure
            }
            try {
                val outcome = session.close(reason)
                childFailure?.let { throw it }
                return outcome.also { lastTermination = it }
            } catch (closeFailure: Throwable) {
                childFailure?.let {
                    it.addSuppressed(closeFailure)
                    throw it
                }
                throw closeFailure
            }
        } finally {
            if (activeSession === session) activeSession = null
        }
    }

    companion object {
        internal fun forTesting(
            sessionFactory: CameraSessionFactory,
            children: ActiveSessionChildren = ActiveSessionChildren.None,
            sessionIDFactory: () -> UUID = UUID::randomUUID,
            activeSessionInstallProbe: ActiveSessionInstallProbe,
        ): SessionMutationCoordinator = SessionMutationCoordinator(
            sessionFactory,
            children,
            sessionIDFactory,
            activeSessionInstallProbe,
        )
    }
}

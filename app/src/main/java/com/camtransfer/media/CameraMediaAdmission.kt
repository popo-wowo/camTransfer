package com.camtransfer.media

import com.camtransfer.runtime.CameraSessionIdentity
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class CameraMediaAdmissionKind {
    GALLERY_SHARED,
    HD_PREVIEW_EXCLUSIVE,
    CATALOG_REPLACEMENT,
    DOWNLOAD_EXCLUSIVE,
    TERMINATING,
}

internal data class CameraMediaLease(
    val leaseID: UUID,
    val sessionID: UUID,
    val sessionGeneration: Long,
    val kind: CameraMediaAdmissionKind,
    val ownerID: String,
    val issuedRevision: Long,
)

internal sealed interface CameraMediaAdmissionState {
    data object Idle : CameraMediaAdmissionState
    data class Active(
        val kind: CameraMediaAdmissionKind,
        val ownerID: String,
    ) : CameraMediaAdmissionState
    data class PendingExclusive(
        val kind: CameraMediaAdmissionKind,
        val ownerID: String,
    ) : CameraMediaAdmissionState
    data object Terminating : CameraMediaAdmissionState
}

internal class CameraMediaAdmissionDenied(message: String) : IllegalStateException(message)

internal interface CameraMediaAccess<out G> {
    val gateway: G
    val admission: CameraMediaAdmissionKind
    suspend fun release()
}

internal class CameraMediaOperationArbiter(
    private val identity: CameraSessionIdentity,
) {
    private val mutex = Mutex()
    private val activeLeases = linkedMapOf<UUID, CameraMediaLease>()
    private var revision = 0L
    private var closed = false
    private val _state = MutableStateFlow<CameraMediaAdmissionState>(CameraMediaAdmissionState.Idle)
    val state: StateFlow<CameraMediaAdmissionState> = _state.asStateFlow()

    suspend fun acquireGalleryShared(ownerID: String): CameraMediaLease = mutex.withLock {
        checkOpen()
        if (_state.value is CameraMediaAdmissionState.PendingExclusive ||
            activeLeases.values.any { it.kind != CameraMediaAdmissionKind.GALLERY_SHARED }
        ) {
            throw CameraMediaAdmissionDenied("gallery admission is blocked by exclusive media work")
        }
        issue(CameraMediaAdmissionKind.GALLERY_SHARED, ownerID)
    }

    suspend fun acquireDownloadExclusive(
        ownerID: String,
        suspendAndJoin: suspend () -> Unit,
    ): CameraMediaLease = acquireExclusive(
        kind = CameraMediaAdmissionKind.DOWNLOAD_EXCLUSIVE,
        ownerID = ownerID,
        suspendAndJoin = suspendAndJoin,
    )

    suspend fun acquireCatalogReplacement(
        ownerID: String,
        suspendAndJoin: suspend () -> Unit,
    ): CameraMediaLease = acquireExclusive(
        kind = CameraMediaAdmissionKind.CATALOG_REPLACEMENT,
        ownerID = ownerID,
        suspendAndJoin = suspendAndJoin,
    )

    private suspend fun acquireExclusive(
        kind: CameraMediaAdmissionKind,
        ownerID: String,
        suspendAndJoin: suspend () -> Unit,
    ): CameraMediaLease {
        val acquisitionRevision = mutex.withLock {
            checkOpen()
            if (_state.value is CameraMediaAdmissionState.PendingExclusive) {
                throw CameraMediaAdmissionDenied("exclusive media admission is already pending")
            }
            if (activeLeases.values.any { it.kind != CameraMediaAdmissionKind.GALLERY_SHARED }) {
                throw CameraMediaAdmissionDenied("exclusive media admission is already active")
            }
            revision += 1
            activeLeases.clear()
            _state.value = CameraMediaAdmissionState.PendingExclusive(
                kind = kind,
                ownerID = ownerID,
            )
            revision
        }
        return try {
            suspendAndJoin()
            mutex.withLock {
                checkOpen()
                check(_state.value == CameraMediaAdmissionState.PendingExclusive(kind, ownerID) && revision == acquisitionRevision) {
                    "download admission was superseded"
                }
                issue(kind, ownerID)
            }
        } catch (error: Throwable) {
            mutex.withLock {
                if (!closed) {
                    _state.value = CameraMediaAdmissionState.Idle
                }
            }
            throw error
        }
    }

    suspend fun release(lease: CameraMediaLease) = mutex.withLock {
        if (activeLeases.remove(lease.leaseID) != null && !closed) {
            _state.value = activeLeases.values.firstOrNull()?.let {
                CameraMediaAdmissionState.Active(it.kind, it.ownerID)
            } ?: CameraMediaAdmissionState.Idle
        }
    }

    suspend fun requireValid(
        lease: CameraMediaLease,
        allowedKinds: Set<CameraMediaAdmissionKind> = CameraMediaAdmissionKind.entries.toSet(),
    ) = mutex.withLock {
        checkOpen()
        val current = activeLeases[lease.leaseID]
        if (current != lease || lease.sessionID != identity.sessionID ||
            lease.sessionGeneration != identity.generation || lease.issuedRevision != revision ||
            lease.kind !in allowedKinds
        ) {
            throw CameraMediaAdmissionDenied("media lease is stale or revoked")
        }
    }

    suspend fun close() = mutex.withLock {
        closed = true
        activeLeases.clear()
        _state.value = CameraMediaAdmissionState.Terminating
    }

    private fun issue(kind: CameraMediaAdmissionKind, ownerID: String): CameraMediaLease {
        val lease = CameraMediaLease(
            leaseID = UUID.randomUUID(),
            sessionID = identity.sessionID,
            sessionGeneration = identity.generation,
            kind = kind,
            ownerID = ownerID,
            issuedRevision = revision,
        )
        activeLeases[lease.leaseID] = lease
        _state.value = CameraMediaAdmissionState.Active(kind, ownerID)
        return lease
    }

    private fun checkOpen() {
        if (closed) throw CameraMediaAdmissionDenied("media admission is closed")
    }
}

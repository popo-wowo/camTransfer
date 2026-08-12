package com.camtransfer.catalog

import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CatalogMediaGateway
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class CameraCatalogRuntime(
    private val snapshotIDFactory: () -> UUID = UUID::randomUUID,
) {
    private val mutex = Mutex()
    private var session: CameraSessionIdentity? = null
    private var catalogGeneration = 0L

    private val _validatedCandidate = MutableStateFlow<CameraCatalogCandidate?>(null)
    val validatedCandidate: StateFlow<CameraCatalogCandidate?> = _validatedCandidate.asStateFlow()

    private val _publishedGallery = MutableStateFlow<CameraGallerySnapshot?>(null)
    val publishedGallery: StateFlow<CameraGallerySnapshot?> = _publishedGallery.asStateFlow()

    suspend fun beginSession(identity: CameraSessionIdentity) = mutex.withLock {
        session = identity
        catalogGeneration = 0
        _validatedCandidate.value = null
        _publishedGallery.value = null
    }

    suspend fun clearSession(identity: CameraSessionIdentity) = mutex.withLock {
        if (session != identity) return@withLock
        session = null
        catalogGeneration = 0
        _validatedCandidate.value = null
        _publishedGallery.value = null
    }

    suspend fun query(
        gateway: CatalogMediaGateway,
        queryFingerprint: String,
        kind: CatalogCandidateKind = CatalogCandidateKind.AUTHORITATIVE,
    ): CameraCatalogCandidate {
        require(queryFingerprint.isNotBlank()) { "catalog query fingerprint must not be blank" }
        val query = mutex.withLock {
            val current = requireNotNull(session) { "catalog session is not active" }
            require(gateway.identity == current) { "catalog gateway belongs to a stale camera session" }
            catalogGeneration += 1
            CameraCatalogQuery(
                CameraCatalogIdentity(
                    cameraID = current.cameraID,
                    sessionID = current.sessionID,
                    catalogGeneration = catalogGeneration,
                    snapshotID = snapshotIDFactory(),
                    queryFingerprint = queryFingerprint,
                ),
            )
        }

        val transportSnapshot = gateway.queryCatalog(query)
        check(transportSnapshot.identity == query.identity) {
            "transport changed CatalogRuntime-owned query identity"
        }
        val candidate = CameraCatalogCandidate(
            identity = query.identity,
            media = transportSnapshot.media.toList(),
            kind = kind,
        )
        return mutex.withLock {
            val current = requireNotNull(session) { "catalog session ended while query was running" }
            check(candidate.identity.belongsTo(current)) { "catalog query belongs to a stale camera session" }
            check(candidate.identity.catalogGeneration == catalogGeneration) {
                "catalog query result belongs to a stale generation"
            }
            validateCandidateMedia(candidate, current)
            _validatedCandidate.value = candidate
            candidate
        }
    }

    suspend fun installGallerySnapshot(candidate: CameraCatalogCandidate): CameraGallerySnapshot =
        mutex.withLock {
            check(candidate.kind == CatalogCandidateKind.AUTHORITATIVE) {
                "ephemeral catalog candidates cannot be installed as Gallery snapshots"
            }
            val current = requireNotNull(session) { "catalog session is not active" }
            check(candidate.identity.belongsTo(current)) { "catalog candidate belongs to a stale session" }
            check(_validatedCandidate.value?.identity == candidate.identity) {
                "only the current validated catalog candidate can be published"
            }
            CameraGallerySnapshot(candidate.identity, candidate.media.toList()).also {
                _publishedGallery.value = it
            }
        }

    suspend fun revokePublishedGallery(identity: CameraCatalogIdentity): Boolean = mutex.withLock {
        if (_publishedGallery.value?.identity != identity) return@withLock false
        _publishedGallery.value = null
        true
    }

    fun isCurrentPublished(identity: CameraCatalogIdentity): Boolean =
        _publishedGallery.value?.identity == identity

    private fun validateCandidateMedia(
        candidate: CameraCatalogCandidate,
        current: CameraSessionIdentity,
    ) {
        require(candidate.media.all { media ->
            media.identity.cameraID == current.cameraID &&
                media.locator.sessionID == current.sessionID
        }) { "catalog candidate contains media from another camera session" }
    }
}

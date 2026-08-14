package com.camtransfer.catalog

import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CatalogMediaGateway
import com.camtransfer.media.GalleryMediaGateway
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import com.camtransfer.protocol.PtpObjectFormat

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

    suspend fun hydrateSelectedMedia(
        gateway: GalleryMediaGateway,
        snapshot: CameraGallerySnapshot,
        orderedHandles: List<Long>,
    ): List<com.camtransfer.media.CameraMediaReference> = hydrateSelectedMedia(
        gatewayIdentity = gateway.identity,
        readObjectInfo = gateway::readObjectInfo,
        snapshot = snapshot,
        orderedHandles = orderedHandles,
    )

    suspend fun hydrateSelectedMedia(
        gatewayIdentity: CameraSessionIdentity,
        readObjectInfo: suspend (com.camtransfer.media.CameraMediaReference) -> com.camtransfer.media.CameraObjectDetails,
        snapshot: CameraGallerySnapshot,
        orderedHandles: List<Long>,
    ): List<com.camtransfer.media.CameraMediaReference> {
        val current = mutex.withLock {
            requireNotNull(session) { "catalog session is not active" }
        }
        require(snapshot.identity.belongsTo(current)) {
            "snapshot belongs to a stale camera session"
        }
        require(gatewayIdentity == current) {
            "metadata gateway belongs to a stale camera session"
        }
        val byHandle = snapshot.media.associateBy { it.locator.objectHandle }
        val uniqueHandles = orderedHandles.distinct()
        require(uniqueHandles.all { it in byHandle }) {
            "selected media is not part of the published Catalog"
        }
        return uniqueHandles.map { handle ->
            val media = requireNotNull(byHandle[handle])
            val details = readObjectInfo(media)
            require(details.size > 0) { "authoritative ObjectInfo has no size for handle=$handle" }
            require(details.filename.isNotBlank() && !details.filename.startsWith("0x")) {
                "authoritative ObjectInfo has no filename for handle=$handle"
            }
            val resolvedFormat = details.format ?: media.identity.format
            require(resolvedFormat != PtpObjectFormat.UNDEFINED) {
                "authoritative ObjectInfo has undefined format for handle=$handle"
            }
            media.copy(
                identity = media.identity.copy(
                    format = resolvedFormat,
                    size = details.size,
                    captureDate = details.captureDate ?: media.identity.captureDate,
                    filename = details.filename,
                    strength = if (media.identity.strength == com.camtransfer.media.CameraMediaIdentityStrength.SESSION_ONLY) {
                        com.camtransfer.media.CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE
                    } else {
                        media.identity.strength
                    },
                ),
                formatHints = media.formatHints + details.formatHints,
                metadataResolved = true,
            )
        }
    }

    suspend fun revokePublishedGallery(identity: CameraCatalogIdentity): Boolean = mutex.withLock {
        if (_publishedGallery.value?.identity != identity) return@withLock false
        _publishedGallery.value = null
        true
    }

    fun isCurrentPublished(identity: CameraCatalogIdentity): Boolean =
        _publishedGallery.value?.identity == identity

    suspend fun startMetadataExpansion(
        gateway: GalleryMediaGateway,
        snapshot: CameraGallerySnapshot,
        onSnapshot: (CameraGallerySnapshot) -> Unit = {},
        batchSize: Int = DEFAULT_METADATA_BATCH_SIZE,
        scope: CoroutineScope? = null,
    ): Job {
        require(batchSize > 0) { "metadata batch size must be positive" }
        require(gateway.identity.sessionID == snapshot.identity.sessionID) {
            "metadata gateway belongs to a stale session"
        }
        require(gateway.identity.generation == requireNotNull(session).generation) {
            "metadata gateway belongs to a stale session generation"
        }
        val ownerScope = scope ?: CoroutineScope(currentCoroutineContext())
        return ownerScope.launch {
            val replacements = snapshot.media.toMutableList()
            var resolvedCount = snapshot.resolvedMetadataCount
            var failedCount = snapshot.failedMetadataCount
            var snapshotRevision = snapshot.snapshotRevision
            snapshot.media.filterNot { it.metadataResolved }.chunked(batchSize).forEach { batch ->
                batch.forEach { media ->
                    val details = try {
                        gateway.readObjectInfo(media)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        failedCount += 1
                        return@forEach
                    }
                    val index = replacements.indexOfFirst {
                        it.locator.objectHandle == media.locator.objectHandle
                    }
                    if (index >= 0) {
                        replacements[index] = media.copy(
                            identity = media.identity.copy(
                                format = details.format ?: media.identity.format,
                                size = details.size,
                                captureDate = details.captureDate ?: media.identity.captureDate,
                                filename = details.filename,
                                strength = com.camtransfer.media.CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE,
                            ),
                            formatHints = media.formatHints + details.formatHints,
                            metadataResolved = true,
                        )
                        resolvedCount += 1
                    }
                }
                val replacement = CameraGallerySnapshot(
                    identity = snapshot.identity,
                    media = replacements.toList(),
                    resolvedMetadataCount = resolvedCount,
                    totalHandles = snapshot.totalHandles,
                    failedMetadataCount = failedCount,
                    metadataComplete = resolvedCount + failedCount >= snapshot.totalHandles,
                    snapshotRevision = ++snapshotRevision,
                )
                val revisionedReplacement = replacement.copy(identity = replacement.identity.copy(snapshotID = snapshotIDFactory()))
                val accepted = mutex.withLock {
                    val current = _publishedGallery.value ?: return@withLock false
                    if (current.identity.cameraID != snapshot.identity.cameraID ||
                        current.identity.sessionID != snapshot.identity.sessionID ||
                        current.identity.catalogGeneration != snapshot.identity.catalogGeneration ||
                        current.snapshotRevision + 1 != revisionedReplacement.snapshotRevision
                    ) return@withLock false
                    _publishedGallery.value = revisionedReplacement
                    // Keep the authoritative Catalog and its Gallery projection on the same
                    // revision. A cancellation between these two publications would otherwise
                    // leave Gallery permanently behind the revision fence on the next resume.
                    onSnapshot(revisionedReplacement)
                    true
                }
                if (!accepted) return@launch
            }
        }
    }

    private fun validateCandidateMedia(
        candidate: CameraCatalogCandidate,
        current: CameraSessionIdentity,
    ) {
        require(candidate.media.all { media ->
            media.identity.cameraID == current.cameraID &&
                media.locator.sessionID == current.sessionID
        }) { "catalog candidate contains media from another camera session" }
    }

    private companion object {
        const val DEFAULT_METADATA_BATCH_SIZE = 12
    }
}

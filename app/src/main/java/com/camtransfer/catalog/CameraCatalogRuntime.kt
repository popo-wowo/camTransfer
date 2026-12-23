package com.camtransfer.catalog

import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraMediaTransportFailurePolicy
import com.camtransfer.media.CatalogMediaGateway
import com.camtransfer.media.GalleryMediaGateway
import com.camtransfer.protocol.PtpObjectFormat
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraCatalogQueryIdentity
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationID
import com.camtransfer.runtime.telemetry.CameraRuntimeCorrelationIDs
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvent
import com.camtransfer.runtime.telemetry.CameraRuntimeLogEvidence
import com.camtransfer.runtime.telemetry.CameraRuntimeOutcome
import com.camtransfer.runtime.telemetry.CameraRuntimeOwner
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetryContext
import com.camtransfer.runtime.telemetry.CameraRuntimeTelemetrySink
import com.camtransfer.runtime.telemetry.emitSafely
import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext

internal interface CameraCatalogInstallation {
    val snapshot: CameraGallerySnapshot
}

private class RuntimeCameraCatalogInstallation(
    val owner: Any,
    val resolution: CameraCatalogResolution,
    override val snapshot: CameraGallerySnapshot,
    val previous: CameraGallerySnapshot?,
) : CameraCatalogInstallation {
    enum class State { PREPARED, INSTALLED, ROLLED_BACK }
    var state: State = State.PREPARED
}

class CameraCatalogRuntime(
    private val snapshotIDFactory: () -> UUID = UUID::randomUUID,
    private val queryIDFactory: () -> UUID = UUID::randomUUID,
    private val telemetry: CameraRuntimeTelemetrySink = CameraRuntimeTelemetrySink.NONE,
) {
    private val mutex = Mutex()
    private var session: CameraSessionIdentity? = null
    private var catalogGeneration = 0L
    private var currentQuery: CameraCatalogQueryIdentity? = null
    private val resolutionOwner = Any()
    private val installationOwner = Any()
    private var activeInstallation: RuntimeCameraCatalogInstallation? = null

    private val _validatedResolution = MutableStateFlow<CameraCatalogResolution?>(null)
    val validatedResolution: StateFlow<CameraCatalogResolution?> = _validatedResolution.asStateFlow()

    private val _publishedGallery = MutableStateFlow<CameraGallerySnapshot?>(null)
    val publishedGallery: StateFlow<CameraGallerySnapshot?> = _publishedGallery.asStateFlow()

    suspend fun beginSession(identity: CameraSessionIdentity) = mutex.withLock {
        session = identity
        catalogGeneration = 0
        currentQuery = null
        activeInstallation = null
        _validatedResolution.value = null
        _publishedGallery.value = null
    }

    suspend fun clearSession(identity: CameraSessionIdentity) = mutex.withLock {
        if (session != identity) return@withLock
        session = null
        catalogGeneration = 0
        currentQuery = null
        activeInstallation = null
        _validatedResolution.value = null
        _publishedGallery.value = null
    }

    suspend fun query(
        gateway: CatalogMediaGateway,
        queryFingerprint: String,
        kind: CatalogCandidateKind = CatalogCandidateKind.AUTHORITATIVE,
    ): CameraCatalogResolution {
        require(queryFingerprint.isNotBlank()) { "catalog query fingerprint must not be blank" }
        val query = mutex.withLock {
            val current = requireNotNull(session) { "catalog session is not active" }
            require(gateway.identity == current) { "catalog gateway belongs to a stale camera session" }
            val queryID = queryIDFactory()
            CameraCatalogQuery(
                CameraCatalogQueryIdentity(
                    cameraID = current.cameraID,
                    sessionID = current.sessionID,
                    queryID = queryID,
                    queryFingerprint = queryFingerprint,
                ),
            ).also { currentQuery = it.identity }
        }
        telemetry.emitSafely(
            catalogEvent(
                event = CameraRuntimeEvent.CATALOG_QUERY_STARTED,
                identity = gateway.identity,
                executionState = CameraRuntimeExecutionState.CATALOG_LOADING,
                queryID = query.identity.queryID,
            )
        )

        val transportSnapshot = gateway.queryCatalog(query)
        check(transportSnapshot.identity == query.identity) {
            "transport changed CatalogRuntime-owned query identity"
        }
        val resolution = CameraCatalogResolution(
            owner = resolutionOwner,
            query = query.identity,
            media = immutableMediaSnapshot(transportSnapshot.media),
            kind = kind,
        )
        val validated = mutex.withLock {
            val current = requireNotNull(session) { "catalog session ended while query was running" }
            check(resolution.query.belongsTo(current)) { "catalog query belongs to a stale camera session" }
            check(resolution.query === currentQuery) {
                "catalog query result belongs to a stale query"
            }
            validateResolutionMedia(resolution, current)
            _validatedResolution.value = resolution
            resolution
        }
        telemetry.emitSafely(
            catalogEvent(
                event = CameraRuntimeEvent.CATALOG_RESOLVED,
                identity = gateway.identity,
                executionState = CameraRuntimeExecutionState.CATALOG_LOADING,
                outcome = CameraRuntimeOutcome.SUCCESS,
                queryID = query.identity.queryID,
                evidence = CameraRuntimeLogEvidence(acceptedCount = validated.media.size),
            )
        )
        return validated
    }

    internal suspend fun prepareGalleryInstallation(
        resolution: CameraCatalogResolution,
    ): CameraCatalogInstallation =
        mutex.withLock {
            validateInstallableResolution(resolution)
            val current = requireNotNull(session)
            RuntimeCameraCatalogInstallation(
                owner = installationOwner,
                resolution = resolution,
                snapshot = CameraGallerySnapshot(
                    identity = CameraCatalogIdentity(
                        cameraID = current.cameraID,
                        sessionID = current.sessionID,
                        catalogGeneration = catalogGeneration + 1,
                        snapshotID = snapshotIDFactory(),
                    ),
                    media = immutableMediaSnapshot(resolution.media),
                ),
                previous = _publishedGallery.value,
            ).also { activeInstallation = it }
        }

    suspend fun installGallerySnapshot(resolution: CameraCatalogResolution): CameraGallerySnapshot {
        val transaction = prepareGalleryInstallation(resolution)
        return commitGalleryInstallation(transaction)
    }

    internal suspend fun commitGalleryInstallation(
        transaction: CameraCatalogInstallation,
    ): CameraGallerySnapshot {
        val (installed, queryID, identity) = mutex.withLock {
            val owned = transaction as? RuntimeCameraCatalogInstallation
            check(owned != null && owned.owner === installationOwner && activeInstallation === owned) {
                "Gallery installation transaction is foreign or stale"
            }
            check(owned.state == RuntimeCameraCatalogInstallation.State.PREPARED) {
                "Gallery installation transaction is not prepared"
            }
            validateInstallableResolution(owned.resolution)
            val current = requireNotNull(session)
            check(owned.snapshot.identity.belongsTo(current)) { "prepared Gallery belongs to a stale session" }
            check(owned.snapshot.identity.catalogGeneration == catalogGeneration + 1) {
                "prepared Gallery generation is stale"
            }
            check(_publishedGallery.value === owned.previous) {
                "published Gallery changed after installation preparation"
            }
            catalogGeneration = owned.snapshot.identity.catalogGeneration
            _publishedGallery.value = owned.snapshot
            owned.state = RuntimeCameraCatalogInstallation.State.INSTALLED
            Triple(owned.snapshot, owned.resolution.query.queryID, current)
        }
        telemetry.emitSafely(
            catalogEvent(
                event = CameraRuntimeEvent.CATALOG_INSTALLED,
                identity = identity,
                executionState = CameraRuntimeExecutionState.CATALOG_LOADING,
                outcome = CameraRuntimeOutcome.SUCCESS,
                queryID = queryID,
                catalogID = installed.identity.snapshotID,
                evidence = CameraRuntimeLogEvidence(acceptedCount = installed.media.size),
            )
        )
        return installed
    }

    internal suspend fun rollbackGalleryInstallation(
        transaction: CameraCatalogInstallation,
    ): Boolean = mutex.withLock {
        val owned = transaction as? RuntimeCameraCatalogInstallation ?: return@withLock false
        if (owned.owner !== installationOwner || activeInstallation !== owned ||
            owned.state != RuntimeCameraCatalogInstallation.State.INSTALLED ||
            _publishedGallery.value !== owned.snapshot
        ) return@withLock false
        _publishedGallery.value = owned.previous
        catalogGeneration = owned.previous?.identity?.catalogGeneration ?: 0L
        currentQuery = null
        _validatedResolution.value = null
        owned.state = RuntimeCameraCatalogInstallation.State.ROLLED_BACK
        activeInstallation = null
        true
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
        return hydrateSelectedMedia(gatewayIdentity, readObjectInfo, snapshot.media, orderedHandles) {
            check(_publishedGallery.value === snapshot) { "Gallery snapshot was replaced or revoked" }
        }
    }

    suspend fun hydrateSelectedMedia(
        gatewayIdentity: CameraSessionIdentity,
        readObjectInfo: suspend (com.camtransfer.media.CameraMediaReference) -> com.camtransfer.media.CameraObjectDetails,
        resolution: CameraCatalogResolution,
        orderedHandles: List<Long>,
    ): List<com.camtransfer.media.CameraMediaReference> {
        return hydrateSelectedMedia(gatewayIdentity, readObjectInfo, resolution.media, orderedHandles) {
            requireCurrentResolution(resolution, it)
        }
    }

    private suspend fun hydrateSelectedMedia(
        gatewayIdentity: CameraSessionIdentity,
        readObjectInfo: suspend (com.camtransfer.media.CameraMediaReference) -> com.camtransfer.media.CameraObjectDetails,
        media: List<com.camtransfer.media.CameraMediaReference>,
        orderedHandles: List<Long>,
        requireCurrent: (CameraSessionIdentity) -> Unit,
    ): List<com.camtransfer.media.CameraMediaReference> {
        suspend fun checkAdmission() = mutex.withLock {
            require(session == gatewayIdentity) { "metadata gateway belongs to a stale camera session" }
            requireCurrent(gatewayIdentity)
        }
        checkAdmission()
        val byHandle = media.associateBy { it.locator.objectHandle }
        val uniqueHandles = orderedHandles.distinct()
        require(uniqueHandles.all { it in byHandle }) {
            "selected media is not part of the published Catalog"
        }
        return uniqueHandles.map { handle ->
            val media = requireNotNull(byHandle[handle])
            val details = readObjectInfo(media)
            checkAdmission()
            require(details.size > 0) { "authoritative ObjectInfo has no size for handle=$handle" }
            require(details.filename.isNotBlank() && !details.filename.startsWith("0x")) {
                "authoritative ObjectInfo has no filename for handle=$handle"
            }
            val resolvedFormat = details.format ?: media.identity.format
            require(resolvedFormat != 0 && resolvedFormat != PtpObjectFormat.UNDEFINED) {
                "authoritative ObjectInfo has undefined format for handle=$handle"
            }
            media.copy(
                identity = media.identity.copy(
                    storageIdentity = details.storageID?.toString() ?: media.identity.storageIdentity,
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
                displayMetadata = details.displayMetadata,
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
        start: CoroutineStart = CoroutineStart.DEFAULT,
    ): Job {
        require(batchSize > 0) { "metadata batch size must be positive" }
        require(snapshot.identity.belongsTo(gateway.identity)) {
            "metadata gateway belongs to a stale session"
        }
        require(mutex.withLock { gateway.identity == session }) {
            "metadata gateway belongs to a stale session generation"
        }
        val ownerScope = scope ?: CoroutineScope(currentCoroutineContext())
        return ownerScope.launch(start = start) {
            val replacements = snapshot.media.toMutableList()
            val indices = replacements.indices.associateBy { replacements[it].locator }
            var resolvedCount = replacements.count { it.metadataResolved }
            // Unresolved members are retried on resume. Count failures for this pass only.
            var failedCount = 0
            var metadataRevision = snapshot.metadataRevision
            snapshot.media.filterNot { it.metadataResolved }.chunked(batchSize).forEach { batch ->
                batch.forEach member@ { media ->
                    val installed = _publishedGallery.value
                    if (installed?.identity != snapshot.identity || installed.metadataRevision != metadataRevision) return@launch
                    val details = try {
                        gateway.readObjectInfo(media)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (CameraMediaTransportFailurePolicy.isFatal(failure)) return@launch
                        failedCount += 1
                        return@member
                    }
                    val index = indices.getValue(media.locator)
                    if (details.size > 0 && details.filename.isNotBlank() && !details.filename.startsWith("0x")) {
                        replacements[index] = media.copy(
                            identity = media.identity.copy(
                                storageIdentity = details.storageID?.toString() ?: media.identity.storageIdentity,
                                format = details.format ?: media.identity.format,
                                size = details.size,
                                captureDate = details.captureDate ?: media.identity.captureDate,
                                filename = details.filename,
                                strength = com.camtransfer.media.CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE,
                            ),
                            formatHints = media.formatHints + details.formatHints,
                            metadataResolved = true,
                            displayMetadata = details.displayMetadata,
                        )
                        resolvedCount += 1
                    } else {
                        failedCount += 1
                    }
                }
                val replacement = CameraGallerySnapshot(
                    identity = snapshot.identity,
                    media = immutableMediaSnapshot(replacements),
                    resolvedMetadataCount = resolvedCount,
                    totalHandles = snapshot.totalHandles,
                    failedMetadataCount = failedCount,
                    metadataComplete = resolvedCount + failedCount >= snapshot.totalHandles,
                    metadataRevision = ++metadataRevision,
                )
                val accepted = mutex.withLock {
                    val current = _publishedGallery.value ?: return@withLock false
                    if (current.identity != snapshot.identity ||
                        current.metadataRevision + 1 != replacement.metadataRevision
                    ) return@withLock false
                    _publishedGallery.value = replacement
                    // Keep the authoritative Catalog and its Gallery projection on the same
                    // revision. A cancellation between these two publications would otherwise
                    // leave Gallery permanently behind the revision fence on the next resume.
                    onSnapshot(replacement)
                    true
                }
                if (!accepted) return@launch
                telemetry.emitSafely(
                    catalogEvent(
                        event = CameraRuntimeEvent.CATALOG_METADATA_REVISED,
                        identity = gateway.identity,
                        executionState = CameraRuntimeExecutionState.GALLERY_READY,
                        outcome = CameraRuntimeOutcome.SUCCESS,
                        catalogID = replacement.identity.snapshotID,
                        evidence = CameraRuntimeLogEvidence(
                            requestedCount = replacement.totalHandles,
                            acceptedCount = replacement.resolvedMetadataCount,
                            rejectedCount = replacement.failedMetadataCount,
                        ),
                    )
                )
            }
        }
    }

    private fun catalogEvent(
        event: CameraRuntimeEvent,
        identity: CameraSessionIdentity,
        executionState: CameraRuntimeExecutionState,
        outcome: CameraRuntimeOutcome? = null,
        queryID: UUID? = null,
        catalogID: UUID? = null,
        evidence: CameraRuntimeLogEvidence = CameraRuntimeLogEvidence(),
    ) = CameraRuntimeLogEvent.create(
        event = event,
        context = CameraRuntimeTelemetryContext(
            sessionID = CameraRuntimeCorrelationID.of(identity.sessionID.toString()),
            generation = identity.generation,
            executionState = executionState,
        ),
        owner = CameraRuntimeOwner.CATALOG_RUNTIME,
        evidence = if (outcome == null) evidence else evidence.copy(outcome = outcome),
        correlations = CameraRuntimeCorrelationIDs(
            queryID = queryID?.let { CameraRuntimeCorrelationID.of(it.toString()) },
            catalogID = catalogID?.let { CameraRuntimeCorrelationID.of(it.toString()) },
        ),
    )

    private fun validateResolutionMedia(
        resolution: CameraCatalogResolution,
        current: CameraSessionIdentity,
    ) {
        // PTP, selection and cache lookups address one handle at a time. Without a
        // verified storage selector the same handle cannot identify two objects.
        val handles = HashSet<Long>(resolution.media.size)
        require(resolution.media.all { handles.add(it.locator.objectHandle) }) {
            "Catalog contains ambiguous object handles"
        }
        require(resolution.media.all { media ->
            media.identity.cameraID == current.cameraID &&
                media.locator.sessionID == current.sessionID
        }) { "catalog resolution contains media from another camera session" }
    }

    private fun validateInstallableResolution(resolution: CameraCatalogResolution) {
        check(resolution.owner === resolutionOwner && _validatedResolution.value === resolution) {
            "only this runtime's current validated catalog resolution can be published"
        }
        check(resolution.kind == CatalogCandidateKind.AUTHORITATIVE) {
            "ephemeral catalog resolutions cannot be installed as Gallery snapshots"
        }
        val current = requireNotNull(session) { "catalog session is not active" }
        check(resolution.query.belongsTo(current)) { "catalog resolution belongs to a stale session" }
        check(currentQuery === resolution.query) {
            "only the current validated catalog resolution can be published"
        }
    }

    private fun requireCurrentResolution(
        resolution: CameraCatalogResolution,
        current: CameraSessionIdentity,
    ) {
        check(resolution.owner === resolutionOwner && _validatedResolution.value === resolution) {
            "catalog resolution is foreign, forged, or superseded"
        }
        require(resolution.query.belongsTo(current)) {
            "catalog resolution belongs to a stale camera session"
        }
        check(currentQuery === resolution.query) {
            "catalog resolution was superseded before metadata hydration"
        }
    }

    private fun immutableMediaSnapshot(
        media: Collection<com.camtransfer.media.CameraMediaReference>,
    ): List<com.camtransfer.media.CameraMediaReference> =
        Collections.unmodifiableList(
            media.mapTo(ArrayList(media.size)) { reference ->
                reference.copy(
                    identity = reference.identity.copy(),
                    locator = reference.locator.copy(),
                    formatHints = Collections.unmodifiableSet(LinkedHashSet(reference.formatHints)),
                )
            },
        )

    private companion object {
        const val DEFAULT_METADATA_BATCH_SIZE = 12
    }
}

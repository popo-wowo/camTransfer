package com.camtransfer.catalog

import com.camtransfer.model.CameraFileFormatHint
import com.camtransfer.media.CameraCatalogQuery
import com.camtransfer.media.CameraCatalogSnapshot
import com.camtransfer.media.CameraMediaCapabilities
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CatalogMediaGateway
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import com.camtransfer.runtime.telemetry.CameraRuntimeEvent
import com.camtransfer.runtime.telemetry.RecordingCameraRuntimeTelemetrySink
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Test

class CameraCatalogRuntimeTest {

    @Test
    fun productionPathEmitsQueryResolutionInstallationAndMetadataRevisionTelemetry() = runBlocking {
        val session = sessionIdentity(generation = 7)
        val sink = RecordingCameraRuntimeTelemetrySink()
        val runtime = CameraCatalogRuntime(
            snapshotIDFactory = { UUID.fromString("00000000-0000-0000-0000-000000000222") },
            queryIDFactory = { UUID.fromString("00000000-0000-0000-0000-000000000111") },
            telemetry = sink,
        )
        runtime.beginSession(session)
        val gateway = object : com.camtransfer.media.CatalogMediaGateway,
            com.camtransfer.media.GalleryMediaGateway {
            override val identity = session
            override val capabilities = CameraMediaCapabilities.wifiPtpDefaults()
            override suspend fun queryCatalog(query: CameraCatalogQuery) =
                CameraCatalogSnapshot(query.identity, listOf(media(session, 1).copy(metadataResolved = false)))
            override suspend fun readObjectInfo(media: CameraMediaReference) =
                com.camtransfer.media.CameraObjectDetails("resolved.JPG", 10)
            override suspend fun readThumbnail(media: CameraMediaReference) = error("unused")
            override suspend fun readPreview(media: CameraMediaReference) = error("unused")
        }

        val resolution = runtime.query(gateway, "all")
        val snapshot = runtime.installGallerySnapshot(resolution)
        runtime.startMetadataExpansion(gateway, snapshot, batchSize = 1).join()

        assertEquals(
            listOf(
                CameraRuntimeEvent.CATALOG_QUERY_STARTED,
                CameraRuntimeEvent.CATALOG_RESOLVED,
                CameraRuntimeEvent.CATALOG_INSTALLED,
                CameraRuntimeEvent.CATALOG_METADATA_REVISED,
            ),
            sink.events.map { it.event },
        )
        assertTrue(sink.events.all { it.context.sessionID.value == session.sessionID.toString() })
        assertTrue(sink.events.all { it.context.generation == 7L })
        assertEquals(
            com.camtransfer.runtime.telemetry.CameraRuntimeExecutionState.CATALOG_LOADING,
            sink.events(CameraRuntimeEvent.CATALOG_INSTALLED).single().context.executionState,
        )
        assertEquals(
            "00000000-0000-0000-0000-000000000111",
            sink.events(CameraRuntimeEvent.CATALOG_RESOLVED).single().correlations.queryID?.value,
        )
        assertEquals(
            "00000000-0000-0000-0000-000000000222",
            sink.events(CameraRuntimeEvent.CATALOG_METADATA_REVISED).single().correlations.catalogID?.value,
        )
    }

    @Test
    fun onlyExplicitAuthoritativeInstallationPublishesGallery() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, listOf(media(session, 1)))
        }

        val resolution = runtime.query(gateway, "all", CatalogCandidateKind.AUTHORITATIVE)

        assertNull(runtime.publishedGallery.value)
        val published = runtime.installGallerySnapshot(resolution)
        assertSame(published, runtime.publishedGallery.value)
        assertEquals(resolution.query.cameraID, published.identity.cameraID)
        assertEquals(resolution.query.sessionID, published.identity.sessionID)
    }

    @Test
    fun ephemeralCandidateCanNeverSatisfyGalleryPublication() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, emptyList())
        }

        val candidate = runtime.query(gateway, "quick", CatalogCandidateKind.EPHEMERAL)
        val failure = runCatching { runtime.installGallerySnapshot(candidate) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertNull(runtime.publishedGallery.value)
    }

    @Test
    fun copiedEphemeralResolutionCannotEscalateToAuthoritativeInstallation() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, listOf(media(session, 1)))
        }
        val candidate = runtime.query(gateway, "quick", CatalogCandidateKind.EPHEMERAL)

        val forged = CameraCatalogResolution(
            owner = candidate.owner,
            query = candidate.query,
            media = candidate.media,
            kind = CatalogCandidateKind.AUTHORITATIVE,
        )
        val failure = runCatching { runtime.installGallerySnapshot(forged) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertNull(runtime.publishedGallery.value)
    }

    @Test
    fun copiedAuthoritativeResolutionCannotReplaceValidatedMedia() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, listOf(media(session, 1)))
        }
        val resolution = runtime.query(gateway, "all")

        val forged = CameraCatalogResolution(
            owner = resolution.owner,
            query = resolution.query,
            media = listOf(media(session, 2)),
            kind = resolution.kind,
        )
        val failure = runCatching { runtime.installGallerySnapshot(forged) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertNull(runtime.publishedGallery.value)
    }

    @Test
    fun validatedResolutionMediaCannotBeMutatedThroughKotlinOrJavaListAliases() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, listOf(media(session, 1), media(session, 2)))
        }
        val resolution = runtime.query(gateway, "all")

        val kotlinMutation = runCatching {
            @Suppress("UNCHECKED_CAST")
            (resolution.media as MutableList<CameraMediaReference>).removeAt(0)
        }.exceptionOrNull()
        val javaMutation = runCatching {
            @Suppress("UNCHECKED_CAST")
            java.util.Collections.reverse(resolution.media as MutableList<CameraMediaReference>)
        }.exceptionOrNull()

        assertTrue(kotlinMutation is UnsupportedOperationException)
        assertTrue(javaMutation is UnsupportedOperationException)
        assertEquals(listOf(1L, 2L), resolution.media.map { it.locator.objectHandle })
    }

    @Test
    fun installationTransactionSnapshotMediaCannotBeMutatedThroughAlias() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, listOf(media(session, 1), media(session, 2)))
        }
        val transaction = runtime.prepareGalleryInstallation(runtime.query(gateway, "all"))

        val mutation = runCatching {
            @Suppress("UNCHECKED_CAST")
            (transaction.snapshot.media as MutableList<CameraMediaReference>).clear()
        }.exceptionOrNull()

        assertTrue(mutation is UnsupportedOperationException)
        assertEquals(listOf(1L, 2L), transaction.snapshot.media.map { it.locator.objectHandle })
    }

    @Test
    fun resolutionDeepCopiesMediaAndSealsNestedFormatHints() = runBlocking {
        val session = sessionIdentity()
        val sourceHints = linkedSetOf(CameraFileFormatHint.JPG)
        val source = media(session, 1).copy(formatHints = sourceHints)
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val resolution = runtime.query(
            FakeCatalogGateway(session) { query -> CameraCatalogSnapshot(query.identity, listOf(source)) },
            "all",
        )
        val published = resolution.media.single()
        val originalQuery = resolution.query
        val originalIdentity = published.identity

        sourceHints += CameraFileFormatHint.RAW
        val nestedMutation = runCatching {
            @Suppress("UNCHECKED_CAST")
            (published.formatHints as MutableSet<CameraFileFormatHint>) += CameraFileFormatHint.HEIF
        }.exceptionOrNull()

        assertNotSame(source, published)
        assertNotSame(source.identity, published.identity)
        assertNotSame(source.locator, published.locator)
        assertEquals(setOf(CameraFileFormatHint.JPG), published.formatHints)
        assertTrue(nestedMutation is UnsupportedOperationException)
        assertEquals(originalQuery, resolution.query)
        assertEquals(originalIdentity, published.identity)
    }

    @Test
    fun transactionAndMetadataReplacementSealNestedFormatHintsAndKeepRevisionIdentityStable() = runBlocking {
        val session = sessionIdentity()
        val sourceHints = linkedSetOf(CameraFileFormatHint.JPG)
        val detailsHints = linkedSetOf(CameraFileFormatHint.RAW)
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val transaction = runtime.prepareGalleryInstallation(
            runtime.query(
                FakeCatalogGateway(session) { query ->
                    CameraCatalogSnapshot(query.identity, listOf(media(session, 1).copy(formatHints = sourceHints)))
                },
                "all",
            ),
        )
        val transactionMutation = runCatching {
            @Suppress("UNCHECKED_CAST")
            (transaction.snapshot.media.single().formatHints as MutableSet<CameraFileFormatHint>).clear()
        }.exceptionOrNull()
        val initial = runtime.commitGalleryInstallation(transaction)
        runtime.startMetadataExpansion(
            gateway = object : com.camtransfer.media.GalleryMediaGateway {
                override val identity = session
                override suspend fun readObjectInfo(media: CameraMediaReference) =
                    com.camtransfer.media.CameraObjectDetails(
                        filename = "resolved.JPG",
                        size = 10,
                        formatHints = detailsHints,
                    )
                override suspend fun readThumbnail(media: CameraMediaReference) = byteArrayOf()
                override suspend fun readPreview(media: CameraMediaReference) = byteArrayOf()
            },
            snapshot = initial,
            batchSize = 1,
        ).join()
        val replacement = requireNotNull(runtime.publishedGallery.value)
        val replacementIdentity = replacement.identity
        val replacementRevision = replacement.metadataRevision

        sourceHints += CameraFileFormatHint.VIDEO
        detailsHints += CameraFileFormatHint.HEIF
        val replacementMutation = runCatching {
            @Suppress("UNCHECKED_CAST")
            (replacement.media.single().formatHints as MutableSet<CameraFileFormatHint>) +=
                CameraFileFormatHint.EXTENDED_STILL_CANDIDATE
        }.exceptionOrNull()

        assertTrue(transactionMutation is UnsupportedOperationException)
        assertTrue(replacementMutation is UnsupportedOperationException)
        assertEquals(setOf(CameraFileFormatHint.JPG, CameraFileFormatHint.RAW), replacement.media.single().formatHints)
        assertEquals(replacementIdentity, replacement.identity)
        assertEquals(replacementRevision, replacement.metadataRevision)
    }

    @Test
    fun anotherRuntimeResolutionCannotInstallWhenQueryIdentityValuesMatch() = runBlocking {
        val session = sessionIdentity()
        val queryID = UUID.randomUUID()
        val firstRuntime = CameraCatalogRuntime(queryIDFactory = { queryID })
        val secondRuntime = CameraCatalogRuntime(queryIDFactory = { queryID })
        firstRuntime.beginSession(session)
        secondRuntime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, listOf(media(session, 1)))
        }
        val foreign = firstRuntime.query(gateway, "same")
        secondRuntime.query(gateway, "same")

        val failure = runCatching { secondRuntime.installGallerySnapshot(foreign) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertNull(secondRuntime.publishedGallery.value)
    }

    @Test
    fun staleResolutionObjectCannotInstallWhenQueryIdentityIsReused() = runBlocking {
        val session = sessionIdentity()
        val queryID = UUID.randomUUID()
        val runtime = CameraCatalogRuntime(queryIDFactory = { queryID })
        runtime.beginSession(session)
        val first = runtime.query(
            FakeCatalogGateway(session) { query -> CameraCatalogSnapshot(query.identity, listOf(media(session, 1))) },
            "same",
        )
        runtime.query(
            FakeCatalogGateway(session) { query -> CameraCatalogSnapshot(query.identity, listOf(media(session, 2))) },
            "same",
        )

        val failure = runCatching { runtime.installGallerySnapshot(first) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertNull(runtime.publishedGallery.value)
    }

    @Test
    fun ephemeralQueryDoesNotAdvanceInstalledGalleryIdentity() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, listOf(media(session, 1)))
        }
        val first = runtime.installGallerySnapshot(runtime.query(gateway, "gallery:first"))

        runtime.query(gateway, "quick:ephemeral", CatalogCandidateKind.EPHEMERAL)
        val second = runtime.installGallerySnapshot(runtime.query(gateway, "gallery:second"))

        assertEquals(first.identity.catalogGeneration + 1, second.identity.catalogGeneration)
    }

    @Test
    fun staleCatalogQueryCannotReplaceCurrentSessionCandidate() = runBlocking {
        val first = sessionIdentity(generation = 1)
        val second = sessionIdentity(generation = 2)
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(first)
        val staleGateway = FakeCatalogGateway(first) { query ->
            queryStarted.complete(Unit)
            releaseQuery.await()
            CameraCatalogSnapshot(query.identity, listOf(media(first, 1)))
        }
        val stale = async { runCatching { runtime.query(staleGateway, "all") } }
        queryStarted.await()

        runtime.beginSession(second)
        releaseQuery.complete(Unit)

        assertTrue(stale.await().isFailure)
        assertFalse(runtime.validatedResolution.value?.query?.sessionID == first.sessionID)
        assertNull(runtime.publishedGallery.value)
    }

    @Test
    fun staleSameSessionQueryCannotAffectInstalledGalleryEvenWithReusedQueryId() = runBlocking {
        val session = sessionIdentity()
        val repeated = UUID.randomUUID()
        val runtime = CameraCatalogRuntime(queryIDFactory = { repeated })
        runtime.beginSession(session)
        val initialGateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, listOf(media(session, 1)))
        }
        val installed = runtime.installGallerySnapshot(runtime.query(initialGateway, "gallery"))
        val staleStarted = CompletableDeferred<Unit>()
        val releaseStale = CompletableDeferred<Unit>()
        val staleGateway = FakeCatalogGateway(session) { query ->
            staleStarted.complete(Unit)
            releaseStale.await()
            CameraCatalogSnapshot(query.identity, listOf(media(session, 2)))
        }

        val stale = async { runCatching { runtime.query(staleGateway, "quick:stale", CatalogCandidateKind.EPHEMERAL) } }
        staleStarted.await()
        runtime.query(initialGateway, "quick:newer", CatalogCandidateKind.EPHEMERAL)
        releaseStale.complete(Unit)

        assertTrue(stale.await().isFailure)
        assertEquals(installed.identity, runtime.publishedGallery.value?.identity)
        assertEquals(listOf(1L), runtime.publishedGallery.value?.media?.map { it.locator.objectHandle })
    }

    @Test
    fun catalogGenerationHasOneMonotonicOwner() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query -> CameraCatalogSnapshot(query.identity, emptyList()) }

        val first = runtime.installGallerySnapshot(runtime.query(gateway, "all"))
        val second = runtime.installGallerySnapshot(runtime.query(gateway, "favorites"))

        assertEquals(first.identity.catalogGeneration + 1, second.identity.catalogGeneration)
    }

    @Test
    fun installationTransactionCommitsExactPreparedSnapshotAndRollsBackItsOwnCommit() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, listOf(media(session, 1)))
        }
        val previous = runtime.installGallerySnapshot(runtime.query(gateway, "first"))
        val resolution = runtime.query(gateway, "second")
        val transaction = runtime.prepareGalleryInstallation(resolution)
        val installed = runtime.commitGalleryInstallation(transaction)

        assertSame(transaction.snapshot, installed)
        assertTrue(runtime.rollbackGalleryInstallation(transaction))

        assertEquals(previous, runtime.publishedGallery.value)
        val replacement = runtime.installGallerySnapshot(runtime.query(gateway, "retry"))
        assertEquals(previous.identity.catalogGeneration + 1, replacement.identity.catalogGeneration)
    }

    @Test
    fun foreignInstallationTransactionCannotCommitOrRollbackAnotherRuntime() = runBlocking {
        val session = sessionIdentity()
        val firstRuntime = CameraCatalogRuntime()
        val secondRuntime = CameraCatalogRuntime()
        firstRuntime.beginSession(session)
        secondRuntime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query -> CameraCatalogSnapshot(query.identity, emptyList()) }
        val transaction = firstRuntime.prepareGalleryInstallation(firstRuntime.query(gateway, "first"))

        assertTrue(runCatching { secondRuntime.commitGalleryInstallation(transaction) }.isFailure)
        assertFalse(secondRuntime.rollbackGalleryInstallation(transaction))
        assertNull(secondRuntime.publishedGallery.value)
    }

    @Test
    fun revokingPublishedGalleryImmediatelyMakesHeldIdentityStale() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, listOf(media(session, 1)))
        }
        val published = runtime.installGallerySnapshot(runtime.query(gateway, "all"))

        runtime.revokePublishedGallery(published.identity)

        assertFalse(runtime.isCurrentPublished(published.identity))
        assertNull(runtime.publishedGallery.value)
    }

    @Test
    fun initialCatalogPublishesAllHandlesWithoutObjectInfoReads() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        var objectInfoReads = 0
        val handles = (1L..2435L).toList()
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, handles.map { media(session, it) })
        }

        val candidate = runtime.query(gateway, "all")
        val published = runtime.installGallerySnapshot(candidate)

        assertEquals(2435, published.media.size)
        assertEquals(handles, published.media.map { it.locator.objectHandle })
        assertEquals(0, objectInfoReads)
    }

    @Test
    fun metadataExpansionPublishesImmutableOrderedReplacementsAndRejectsStaleGeneration() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val firstRead = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, listOf(media(session, 1), media(session, 2)))
        }
        val candidate = runtime.query(gateway, "all")
        val initial = runtime.installGallerySnapshot(candidate)
        val snapshots = mutableListOf<CameraGallerySnapshot>()
        val job = runtime.startMetadataExpansion(
            gateway = object : com.camtransfer.media.GalleryMediaGateway {
                override val identity = session
                override suspend fun readObjectInfo(media: CameraMediaReference): com.camtransfer.media.CameraObjectDetails {
                    if (media.locator.objectHandle == 1L) {
                        firstRead.complete(Unit)
                        releaseRead.await()
                    }
                    return com.camtransfer.media.CameraObjectDetails("DSCF${media.locator.objectHandle}.JPG", 10L)
                }
                override suspend fun readThumbnail(media: CameraMediaReference) = byteArrayOf()
                override suspend fun readPreview(media: CameraMediaReference) = byteArrayOf()
            },
            snapshot = initial,
            onSnapshot = { snapshots += it },
            batchSize = 1,
        )
        firstRead.await()
        runtime.beginSession(session.copy(sessionID = UUID.randomUUID()))
        releaseRead.complete(Unit)
        job.join()

        assertTrue(snapshots.isEmpty())
        assertEquals(initial.media, initial.media.toList())
        assertNull(runtime.publishedGallery.value)
    }

    @Test
    fun metadataExpansionPublishesImmutableBatchesInOriginalCameraOrder() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val ordered = listOf(9L, 3L, 7L)
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, ordered.map { media(session, it) })
        }
        val initial = runtime.installGallerySnapshot(runtime.query(gateway, "all"))
        val snapshots = mutableListOf<CameraGallerySnapshot>()

        runtime.startMetadataExpansion(
            gateway = object : com.camtransfer.media.GalleryMediaGateway {
                override val identity = session
                override suspend fun readObjectInfo(media: CameraMediaReference) =
                    com.camtransfer.media.CameraObjectDetails(
                        filename = "DSCF${media.locator.objectHandle}.JPG",
                        size = media.locator.objectHandle * 100,
                    )
                override suspend fun readThumbnail(media: CameraMediaReference) = byteArrayOf()
                override suspend fun readPreview(media: CameraMediaReference) = byteArrayOf()
            },
            snapshot = initial,
            onSnapshot = { snapshots += it },
            batchSize = 2,
        ).join()

        assertEquals(listOf(2, 3), snapshots.map { it.resolvedMetadataCount })
        assertEquals(ordered, snapshots.last().media.map { it.locator.objectHandle })
        assertEquals(listOf("DSCF9.JPG", "DSCF3.JPG", "DSCF7.JPG"), snapshots.last().media.map { it.identity.filename })
        assertEquals("DSCF0001.JPG", initial.media.first().identity.filename)
        assertFalse(initial.media === snapshots.last().media)
    }

    @Test
    fun oneFailedObjectInfoIsSkippedWithoutStoppingLaterMetadata() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val candidate = runtime.query(
            FakeCatalogGateway(session) { query ->
                CameraCatalogSnapshot(query.identity, listOf(media(session, 1), media(session, 2), media(session, 3)))
            },
            "all",
        )
        val initial = runtime.installGallerySnapshot(candidate)

        runtime.startMetadataExpansion(
            gateway = object : com.camtransfer.media.GalleryMediaGateway {
                override val identity = session
                override suspend fun readObjectInfo(media: CameraMediaReference): com.camtransfer.media.CameraObjectDetails {
                    if (media.locator.objectHandle == 2L) error("unavailable")
                    return com.camtransfer.media.CameraObjectDetails("resolved-${media.locator.objectHandle}.JPG", 10)
                }
                override suspend fun readThumbnail(media: CameraMediaReference) = byteArrayOf()
                override suspend fun readPreview(media: CameraMediaReference) = byteArrayOf()
            },
            snapshot = initial,
            batchSize = 1,
        ).join()

        val published = requireNotNull(runtime.publishedGallery.value)
        assertEquals(2, published.resolvedMetadataCount)
        assertEquals("resolved-1.JPG", published.media[0].identity.filename)
        assertEquals("DSCF0001.JPG", published.media[1].identity.filename)
        assertEquals("resolved-3.JPG", published.media[2].identity.filename)
        assertEquals(3, published.totalHandles)
        assertEquals(1, published.failedMetadataCount)
        assertTrue(published.metadataComplete)
    }

    @Test
    fun everyMetadataReplacementKeepsSnapshotIdAndAdvancesMetadataRevision() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime(snapshotIDFactory = UUID::randomUUID)
        runtime.beginSession(session)
        val initial = runtime.installGallerySnapshot(runtime.query(
            FakeCatalogGateway(session) { query -> CameraCatalogSnapshot(query.identity, listOf(media(session, 1), media(session, 2))) },
            "all",
        ))
        val replacements = mutableListOf<CameraGallerySnapshot>()
        runtime.startMetadataExpansion(
            gateway = resolvingGateway(session),
            snapshot = initial,
            batchSize = 1,
            onSnapshot = { replacements += it },
        ).join()

        assertEquals(2, replacements.size)
        assertEquals(listOf(initial.identity, initial.identity), replacements.map { it.identity })
        assertEquals(listOf(1L, 2L), replacements.map { it.metadataRevision })
    }

    @Test
    fun metadataExpansionKeepsInstalledIdentityAndIncrementsMetadataRevision() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val initial = runtime.installGallerySnapshot(
            runtime.query(
                FakeCatalogGateway(session) { query ->
                    CameraCatalogSnapshot(query.identity, listOf(media(session, 1)))
                },
                "all",
            ),
        )

        runtime.startMetadataExpansion(
            gateway = resolvingGateway(session),
            snapshot = initial,
            batchSize = 1,
        ).join()

        val replacement = requireNotNull(runtime.publishedGallery.value)
        assertEquals(initial.identity, replacement.identity)
        assertEquals(initial.metadataRevision + 1, replacement.metadataRevision)
    }

    @Test
    fun expansionRejectsGatewayWithSameSessionIdButWrongRuntimeGeneration() = runBlocking {
        val session = sessionIdentity(generation = 4)
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val initial = runtime.installGallerySnapshot(runtime.query(
            FakeCatalogGateway(session) { query -> CameraCatalogSnapshot(query.identity, listOf(media(session, 1))) },
            "all",
        ))
        val staleGateway = resolvingGateway(session.copy(generation = 3))

        val failure = runCatching { runtime.startMetadataExpansion(staleGateway, initial) }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
    }

    private fun resolvingGateway(session: CameraSessionIdentity) = object : com.camtransfer.media.GalleryMediaGateway {
        override val identity = session
        override suspend fun readObjectInfo(media: CameraMediaReference) =
            com.camtransfer.media.CameraObjectDetails("resolved-${media.locator.objectHandle}.JPG", 10)
        override suspend fun readThumbnail(media: CameraMediaReference) = byteArrayOf()
        override suspend fun readPreview(media: CameraMediaReference) = byteArrayOf()
    }

    @Test
    fun cancellingMetadataExpansionStopsBeforeReadingLaterHandles() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val initial = runtime.installGallerySnapshot(
            runtime.query(
                FakeCatalogGateway(session) { query ->
                    CameraCatalogSnapshot(query.identity, listOf(media(session, 1), media(session, 2)))
                },
                "all",
            ),
        )
        val firstRead = CompletableDeferred<Unit>()
        val continueFirstRead = CompletableDeferred<Unit>()
        val reads = mutableListOf<Long>()
        val job = runtime.startMetadataExpansion(
            gateway = object : com.camtransfer.media.GalleryMediaGateway {
                override val identity = session
                override suspend fun readObjectInfo(media: CameraMediaReference): com.camtransfer.media.CameraObjectDetails {
                    reads += media.locator.objectHandle
                    if (media.locator.objectHandle == 1L) {
                        firstRead.complete(Unit)
                        try {
                            continueFirstRead.await()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        }
                    }
                    return com.camtransfer.media.CameraObjectDetails("resolved.JPG", 10)
                }
                override suspend fun readThumbnail(media: CameraMediaReference) = byteArrayOf()
                override suspend fun readPreview(media: CameraMediaReference) = byteArrayOf()
            },
            snapshot = initial,
            batchSize = 1,
        )

        firstRead.await()
        job.cancelAndJoin()

        assertEquals(listOf(1L), reads)
    }

    @Test
    fun twoStorageIdsWithSameHandleCannotReplacePublishedGallery() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val first = media(session, 7)
        val otherCard = first.copy(
            identity = first.identity.copy(storageIdentity = "2"),
            locator = first.locator.copy(storageID = 2),
        )
        val good = FakeCatalogGateway(session) { CameraCatalogSnapshot(it.identity, listOf(first)) }
        val previous = runtime.installGallerySnapshot(runtime.query(good, "storage-a"))
        val ambiguous = FakeCatalogGateway(session) { CameraCatalogSnapshot(it.identity, listOf(first, otherCard)) }
        assertTrue(runCatching { runtime.query(ambiguous, "both") }.isFailure)
        assertSame(previous, runtime.publishedGallery.value)
    }

    @Test
    fun revokedSnapshotCannotCompleteHydrationOrReadNextHandle() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) {
            CameraCatalogSnapshot(it.identity, listOf(media(session, 1), media(session, 2)))
        }
        val installed = runtime.installGallerySnapshot(runtime.query(gateway, "all"))
        var reads = 0
        val result = runCatching {
            runtime.hydrateSelectedMedia(session, {
                reads++
                runtime.revokePublishedGallery(installed.identity)
                com.camtransfer.media.CameraObjectDetails("file.JPG", 20L, 0x3801)
            }, installed, listOf(1, 2))
        }
        assertTrue(result.isFailure)
        assertEquals(1, reads)
    }

    private class FakeCatalogGateway(
        override val identity: CameraSessionIdentity,
        private val query: suspend (CameraCatalogQuery) -> CameraCatalogSnapshot,
    ) : CatalogMediaGateway {
        override val capabilities = CameraMediaCapabilities.wifiPtpDefaults()
        override suspend fun queryCatalog(query: CameraCatalogQuery): CameraCatalogSnapshot = this.query(query)
    }

    private fun sessionIdentity(generation: Long = 1) = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = "camera-a",
        transport = CameraTransportKind.WIFI_PTP,
        generation = generation,
    )

    private fun media(session: CameraSessionIdentity, handle: Long) = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = session.cameraID,
            storageIdentity = "1",
            persistentObjectUID = null,
            parentPathFingerprint = "dcim/100_fuji",
            format = 0x3801,
            size = 10,
            captureDate = "20260802T100000",
            filename = "DSCF0001.JPG",
            strength = CameraMediaIdentityStrength.STORAGE_PATH_EXACT,
        ),
        locator = CameraMediaLocator(session.sessionID, 1, handle),
        metadataResolved = false,
    )
}

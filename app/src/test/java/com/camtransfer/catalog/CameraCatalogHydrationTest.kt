package com.camtransfer.catalog

import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraObjectDetails
import com.camtransfer.media.GalleryMediaGateway
import com.camtransfer.runtime.CameraCatalogIdentity
import com.camtransfer.runtime.CameraRuntimeMediaKey
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraTransportKind
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class CameraCatalogHydrationTest {

    @Test
    fun supersededResolutionCannotAdmitMetadataHydration() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val first = runtime.query(
            gateway = catalogGateway(session, listOf(placeholder(session, 7))),
            queryFingerprint = "quick:first",
            kind = CatalogCandidateKind.EPHEMERAL,
        )
        runtime.query(
            gateway = catalogGateway(session, listOf(placeholder(session, 9))),
            queryFingerprint = "quick:second",
            kind = CatalogCandidateKind.EPHEMERAL,
        )
        var reads = 0

        val failure = runCatching {
            runtime.hydrateSelectedMedia(
                gatewayIdentity = session,
                readObjectInfo = {
                    reads += 1
                    CameraObjectDetails("resolved.JPG", 10, format = 0x3801)
                },
                resolution = first,
                orderedHandles = listOf(7),
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(0, reads)
    }

    @Test
    fun copiedResolutionCannotReplaceMediaForHydration() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val resolution = runtime.query(
            gateway = catalogGateway(session, listOf(placeholder(session, 7))),
            queryFingerprint = "quick",
            kind = CatalogCandidateKind.EPHEMERAL,
        )
        var reads = 0

        val forged = CameraCatalogResolution(
            owner = resolution.owner,
            query = resolution.query,
            media = listOf(placeholder(session, 9)),
            kind = resolution.kind,
        )
        val failure = runCatching {
            runtime.hydrateSelectedMedia(
                gatewayIdentity = session,
                readObjectInfo = {
                    reads += 1
                    CameraObjectDetails("resolved.JPG", 10, format = 0x3801)
                },
                resolution = forged,
                orderedHandles = listOf(9),
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(0, reads)
    }

    @Test
    fun foreignAndStaleResolutionObjectsCannotHydrateWhenQueryIdentityValuesMatch() = runBlocking {
        val session = sessionIdentity()
        val queryID = UUID.randomUUID()
        val firstRuntime = CameraCatalogRuntime(queryIDFactory = { queryID })
        val secondRuntime = CameraCatalogRuntime(queryIDFactory = { queryID })
        firstRuntime.beginSession(session)
        secondRuntime.beginSession(session)
        val gateway = catalogGateway(session, listOf(placeholder(session, 7)))
        val foreign = firstRuntime.query(gateway, "same", CatalogCandidateKind.EPHEMERAL)
        val stale = secondRuntime.query(gateway, "same", CatalogCandidateKind.EPHEMERAL)
        secondRuntime.query(gateway, "same", CatalogCandidateKind.EPHEMERAL)
        var reads = 0

        listOf(foreign, stale).forEach { resolution ->
            val failure = runCatching {
                secondRuntime.hydrateSelectedMedia(
                    gatewayIdentity = session,
                    readObjectInfo = {
                        reads += 1
                        CameraObjectDetails("resolved.JPG", 10, format = 0x3801)
                    },
                    resolution = resolution,
                    orderedHandles = listOf(7),
                )
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
        }
        assertEquals(0, reads)
    }

    @Test
    fun resolutionSupersededDuringObjectInfoReadsCannotReturnHydratedMedia() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = catalogGateway(session, listOf(placeholder(session, 7)))
        val first = runtime.query(gateway, "quick:first", CatalogCandidateKind.EPHEMERAL)
        val readStarted = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        val hydration = async {
            runCatching {
                runtime.hydrateSelectedMedia(
                    gatewayIdentity = session,
                    readObjectInfo = {
                        readStarted.complete(Unit)
                        releaseRead.await()
                        CameraObjectDetails("DSCF0007.JPG", 700, format = 0x3801)
                    },
                    resolution = first,
                    orderedHandles = listOf(7),
                )
            }
        }
        readStarted.await()

        runtime.query(gateway, "quick:second", CatalogCandidateKind.EPHEMERAL)
        releaseRead.complete(Unit)

        assertTrue(hydration.await().isFailure)
    }

    @Test
    fun hydratesSelectedPlaceholdersInSelectionOrderBeforeDownloadAdmission() = runBlocking {
        val session = sessionIdentity()
        val snapshot = CameraGallerySnapshot(
            identity = catalogIdentity(session),
            media = listOf(placeholder(session, 7), placeholder(session, 9)),
        )
        val gateway = RecordingGateway(session)
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)

        val hydrated = runtime.hydrateSelectedMedia(
            gateway = gateway,
            snapshot = snapshot,
            orderedHandles = listOf(9, 7),
        )

        assertEquals(listOf(9L, 7L), hydrated.map { it.locator.objectHandle })
        assertEquals(listOf(9L, 7L), gateway.reads)
        assertEquals(listOf("DSCF0009.JPG", "DSCF0007.JPG"), hydrated.map { it.identity.filename })
        assertTrue(hydrated.all { it.identity.size > 0 })
        assertTrue(hydrated.all { it.identity.strength != CameraMediaIdentityStrength.SESSION_ONLY })
        assertTrue(hydrated.all { it.metadataResolved })
    }

    @Test
    fun undefinedAuthoritativeFormatIsRejectedBeforeBatchCreation() {
        val session = sessionIdentity()
        val snapshot = CameraGallerySnapshot(catalogIdentity(session), listOf(placeholder(session, 7)))
        val runtime = CameraCatalogRuntime()
        runBlocking { runtime.beginSession(session) }
        val gateway = object : GalleryMediaGateway {
            override val identity = session
            override suspend fun readObjectInfo(media: CameraMediaReference) =
                CameraObjectDetails("DSCF0007.JPG", 700, format = 0x3000)
            override suspend fun readThumbnail(media: CameraMediaReference) = error("unused")
            override suspend fun readPreview(media: CameraMediaReference) = error("unused")
        }

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { runtime.hydrateSelectedMedia(gateway, snapshot, listOf(7)) }
        }
    }

    @Test
    fun metadataHydrationDoesNotChangeStableRuntimeMediaKey() = runBlocking {
        val session = sessionIdentity()
        val unresolved = placeholder(session, 7).copy(
            identity = placeholder(session, 7).identity.copy(
                storageIdentity = "1",
                parentPathFingerprint = "dcim/100_fuji",
                filename = "UNRESOLVED.JPG",
                size = 1,
                strength = CameraMediaIdentityStrength.STORAGE_PATH_EXACT,
            ),
        )
        val snapshot = CameraGallerySnapshot(catalogIdentity(session), listOf(unresolved))
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)

        val hydrated = runtime.hydrateSelectedMedia(
            gateway = RecordingGateway(session),
            snapshot = snapshot,
            orderedHandles = listOf(7),
        ).single()

        assertEquals(CameraRuntimeMediaKey.forMedia(unresolved), CameraRuntimeMediaKey.forMedia(hydrated))
        assertEquals(
            "media:${session.cameraID}:${session.sessionID}:7:original",
            CameraRuntimeMediaKey.forMedia(hydrated),
        )
    }

    private class RecordingGateway(
        override val identity: CameraSessionIdentity,
    ) : GalleryMediaGateway {
        val reads = mutableListOf<Long>()

        override suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails {
            val handle = media.locator.objectHandle
            reads += handle
            return CameraObjectDetails(
                filename = "DSCF%04d.JPG".format(handle),
                size = handle * 100,
                format = 0x3801,
                captureDate = "20260814T120000",
            )
        }

        override suspend fun readThumbnail(media: CameraMediaReference) = error("unused")
        override suspend fun readPreview(media: CameraMediaReference) = error("unused")
    }

    private fun catalogGateway(
        session: CameraSessionIdentity,
        media: List<CameraMediaReference>,
    ) = object : com.camtransfer.media.CatalogMediaGateway {
        override val identity = session
        override val capabilities = com.camtransfer.media.CameraMediaCapabilities.wifiPtpDefaults()
        override suspend fun queryCatalog(query: com.camtransfer.media.CameraCatalogQuery) =
            com.camtransfer.media.CameraCatalogSnapshot(query.identity, media)
    }

    private fun sessionIdentity() = CameraSessionIdentity(
        sessionID = UUID.randomUUID(),
        cameraID = "camera-a",
        transport = CameraTransportKind.WIFI_PTP,
        generation = 4,
    )

    private fun catalogIdentity(session: CameraSessionIdentity) = CameraCatalogIdentity(
        cameraID = session.cameraID,
        sessionID = session.sessionID,
        catalogGeneration = 1,
        snapshotID = UUID.randomUUID(),
    )

    private fun placeholder(session: CameraSessionIdentity, handle: Long) = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = session.cameraID,
            storageIdentity = "0",
            persistentObjectUID = null,
            parentPathFingerprint = null,
            format = 0,
            size = 0,
            captureDate = "",
            filename = "0x%08X".format(handle),
            strength = CameraMediaIdentityStrength.SESSION_ONLY,
        ),
        locator = CameraMediaLocator(session.sessionID, 0, handle),
        metadataResolved = false,
    )
}

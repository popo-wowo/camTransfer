package com.camtransfer.catalog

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
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraCatalogRuntimeTest {

    @Test
    fun onlyExplicitAuthoritativeInstallationPublishesGallery() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query ->
            CameraCatalogSnapshot(query.identity, listOf(media(session, 1)))
        }

        val candidate = runtime.query(gateway, "all", CatalogCandidateKind.AUTHORITATIVE)

        assertNull(runtime.publishedGallery.value)
        val published = runtime.installGallerySnapshot(candidate)
        assertSame(published, runtime.publishedGallery.value)
        assertEquals(candidate.identity, published.identity)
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
        assertFalse(runtime.validatedCandidate.value?.identity?.sessionID == first.sessionID)
        assertNull(runtime.publishedGallery.value)
    }

    @Test
    fun catalogGenerationHasOneMonotonicOwner() = runBlocking {
        val session = sessionIdentity()
        val runtime = CameraCatalogRuntime()
        runtime.beginSession(session)
        val gateway = FakeCatalogGateway(session) { query -> CameraCatalogSnapshot(query.identity, emptyList()) }

        val first = runtime.query(gateway, "all")
        val second = runtime.query(gateway, "favorites")

        assertEquals(first.identity.catalogGeneration + 1, second.identity.catalogGeneration)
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
    )
}

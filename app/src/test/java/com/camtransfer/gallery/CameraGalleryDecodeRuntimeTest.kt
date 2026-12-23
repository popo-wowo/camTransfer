package com.camtransfer.gallery

import com.camtransfer.media.CameraDecodedState
import com.camtransfer.media.CameraDecodeFailureKind
import com.camtransfer.media.CameraMediaDisplayMetadata
import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength
import com.camtransfer.media.CameraMediaLocator
import com.camtransfer.media.CameraMediaReference
import com.camtransfer.media.CameraPreviewVariant
import com.camtransfer.runtime.CameraCatalogIdentity
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraGalleryDecodeRuntimeTest {

    @Test
    fun sameVariantAndHandleDecodeIsSingleFlight() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val identity = catalogIdentity()
        val runtime = CameraGalleryDecodeRuntime(
            decoder = { bytes, _ ->
                calls += 1
                started.complete(Unit)
                release.await()
                CameraDecodedImage(bytes.copyOf())
            },
            isCurrentCatalog = { true },
        )

        val first = async { runtime.decode(identity, 1L, CameraPreviewVariant.THUMBNAIL, jpeg(1)) }
        started.await()
        val second = async { runtime.decode(identity, 1L, CameraPreviewVariant.THUMBNAIL, jpeg(1)) }
        release.complete(Unit)

        assertTrue(first.await() is CameraDecodedState.DecodedReady)
        assertTrue(second.await() is CameraDecodedState.DecodedReady)
        assertEquals(1, calls)
        runtime.cancelAndJoin()
        assertNull(runtime.cached(identity, 1L, CameraPreviewVariant.THUMBNAIL))
    }

    @Test
    fun decodeNullExceptionAndOomHaveDistinctFailureKinds() = runBlocking {
        val identity = catalogIdentity()
        suspend fun resultFor(decoder: suspend (ByteArray, CameraPreviewVariant) -> CameraDecodedImage?) =
            CameraGalleryDecodeRuntime(decoder, isCurrentCatalog = { true }).let { runtime ->
                runtime.decode(identity, 1L, CameraPreviewVariant.HIGH_DEFINITION, jpeg(1)).also {
                    runtime.cancelAndJoin()
                }
            }

        val nullResult = resultFor { _, _ -> null }
        val exceptionResult = resultFor { _, _ -> error("decode failed") }
        val oomResult = resultFor { _, _ -> throw OutOfMemoryError("pressure") }

        assertEquals(CameraDecodeFailureKind.DECODER_RETURNED_NULL, (nullResult as CameraDecodedState.Failed).kind)
        assertEquals(CameraDecodeFailureKind.DECODE_EXCEPTION, (exceptionResult as CameraDecodedState.Failed).kind)
        assertEquals(CameraDecodeFailureKind.OUT_OF_MEMORY, (oomResult as CameraDecodedState.Failed).kind)
    }

    @Test
    fun stalePublicationAndLruEvictionDoNotLeakNormalCacheEntries() = runBlocking {
        val identity = catalogIdentity()
        var current = true
        val runtime = CameraGalleryDecodeRuntime(
            decoder = { bytes, _ -> CameraDecodedImage(bytes.copyOf()) },
            isCurrentCatalog = { current },
            maxCacheEntries = 2,
        )

        assertTrue(runtime.decode(identity, 1, CameraPreviewVariant.THUMBNAIL, jpeg(1)) is CameraDecodedState.DecodedReady)
        assertTrue(runtime.decode(identity, 2, CameraPreviewVariant.THUMBNAIL, jpeg(2)) is CameraDecodedState.DecodedReady)
        runtime.cached(identity, 1, CameraPreviewVariant.THUMBNAIL)
        assertTrue(runtime.decode(identity, 3, CameraPreviewVariant.THUMBNAIL, jpeg(3)) is CameraDecodedState.DecodedReady)
        assertNull(runtime.cached(identity, 2, CameraPreviewVariant.THUMBNAIL))
        current = false
        val staleCached = runtime.decode(identity, 1, CameraPreviewVariant.THUMBNAIL, jpeg(1))
        val stale = runtime.decode(identity, 4, CameraPreviewVariant.THUMBNAIL, jpeg(4))

        assertEquals(CameraDecodeFailureKind.STALE_PUBLICATION, (staleCached as CameraDecodedState.Failed).kind)
        assertEquals(CameraDecodeFailureKind.STALE_PUBLICATION, (stale as CameraDecodedState.Failed).kind)
        assertNull(runtime.cached(identity, 4, CameraPreviewVariant.THUMBNAIL))
        assertFalse(runtime.cacheDegraded(identity, 5, CameraPreviewVariant.THUMBNAIL, CameraDecodedState.DegradedDecoded(5)))
        runtime.cancelAndJoin()
    }

    @Test
    fun decodedCacheUsesMemoryBudgetEvenBelowEntryLimit() = runBlocking {
        val identity = catalogIdentity()
        val runtime = CameraGalleryDecodeRuntime(
            decoder = { _, _ -> CameraDecodedImage(ByteArray(1024 * 1024)) },
            isCurrentCatalog = { true },
        )

        for (handle in 1L..40L) {
            runtime.decode(identity, handle, CameraPreviewVariant.THUMBNAIL, jpeg(handle.toInt()))
        }

        assertNull(runtime.cached(identity, 1, CameraPreviewVariant.THUMBNAIL))
        assertTrue(runtime.cached(identity, 40, CameraPreviewVariant.THUMBNAIL) != null)
        runtime.cancelAndJoin()
    }

    @Test
    fun displayMetadataChangeRebuildsDecodedArtifactWithoutChangingCatalogIdentity() = runBlocking {
        val identity = catalogIdentity()
        var transforms = 0
        val runtime = CameraGalleryDecodeRuntime(
            decoder = { bytes, _ -> CameraDecodedImage(bytes.copyOf()) },
            isCurrentCatalog = { true },
            displayTransformer = { decoded, _, _, _ ->
                transforms += 1
                decoded
            },
        )
        val landscape = media(identity, CameraMediaDisplayMetadata(orientation = 1))
        val portrait = media(identity, CameraMediaDisplayMetadata(orientation = 2))

        assertTrue(runtime.decode(identity, landscape, CameraPreviewVariant.THUMBNAIL, jpeg(1)) is CameraDecodedState.DecodedReady)
        assertTrue(runtime.decode(identity, portrait, CameraPreviewVariant.THUMBNAIL, jpeg(1)) is CameraDecodedState.DecodedReady)

        assertEquals(2, transforms)
        runtime.cancelAndJoin()
    }

    private fun catalogIdentity() = CameraCatalogIdentity(
        cameraID = "camera-a",
        sessionID = UUID.randomUUID(),
        catalogGeneration = 1,
        snapshotID = UUID.randomUUID(),
    )

    private fun media(
        catalog: CameraCatalogIdentity,
        displayMetadata: CameraMediaDisplayMetadata,
    ) = CameraMediaReference(
        identity = CameraMediaIdentity(
            cameraID = catalog.cameraID,
            storageIdentity = "1",
            persistentObjectUID = null,
            parentPathFingerprint = null,
            format = 0x3801,
            size = 10,
            captureDate = "20260814T120000",
            filename = "DSCF0001.JPG",
            strength = CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE,
        ),
        locator = CameraMediaLocator(catalog.sessionID, 1, 1),
        displayMetadata = displayMetadata,
    )

    private fun jpeg(value: Int) = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), value.toByte(), 0xFF.toByte(), 0xD9.toByte(),
    )
}

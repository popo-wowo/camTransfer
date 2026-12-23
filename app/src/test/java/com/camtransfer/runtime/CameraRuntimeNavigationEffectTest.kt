package com.camtransfer.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraRuntimeNavigationEffectTest {
    @Test
    fun publishesMonotonicallyIncreasingEffectIDsAndAcknowledgesExactlyOne() {
        val holder = CameraRuntimeNavigationEffectStateHolder()

        val home = holder.publish(CameraRuntimeNavigationDestination.Home)
        assertEquals(1L, home.effectID)
        assertEquals(home, holder.pendingEffect())

        holder.acknowledge(home.effectID)
        assertNull(holder.pendingEffect())

        val gallery = holder.publish(CameraRuntimeNavigationDestination.Gallery)
        assertEquals(2L, gallery.effectID)
        assertEquals(gallery, holder.pendingEffect())
    }

    @Test
    fun recreationDoesNotReplayAcknowledgedEffect() {
        val first = CameraRuntimeNavigationEffectStateHolder()
        val effect = first.publish(CameraRuntimeNavigationDestination.Home)
        first.acknowledge(effect.effectID)

        val recreated = CameraRuntimeNavigationEffectStateHolder(first.snapshot())

        assertNull(recreated.pendingEffect())
    }

    @Test
    fun recreationRetainsUnacknowledgedEffect() {
        val first = CameraRuntimeNavigationEffectStateHolder()
        val effect = first.publish(CameraRuntimeNavigationDestination.Gallery)

        val recreated = CameraRuntimeNavigationEffectStateHolder(first.snapshot())

        assertEquals(effect, recreated.pendingEffect())
    }

    @Test
    fun recreationKeepsNewEffectIDAboveRestoredAcknowledgement() {
        val recreated = CameraRuntimeNavigationEffectStateHolder(
            CameraRuntimeNavigationEffectSnapshot(
                nextEffectID = 1,
                acknowledgedEffectID = 42,
            ),
        )

        assertEquals(
            43L,
            recreated.publish(CameraRuntimeNavigationDestination.Home).effectID,
        )
    }
}

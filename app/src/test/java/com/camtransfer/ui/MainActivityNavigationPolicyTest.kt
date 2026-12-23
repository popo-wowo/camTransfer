package com.camtransfer.ui

import com.camtransfer.runtime.CameraRuntimeNavigationDestination
import com.camtransfer.runtime.CameraRuntimeNavigationEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File
import org.junit.Test

class MainActivityNavigationPolicyTest {
    @Test
    fun everyRuntimeDestinationMapsToExactlyOneActivityDestination() {
        assertEquals(
            MainActivityDestination.CONNECT,
            MainActivityNavigationPolicy.destinationFor(CameraRuntimeNavigationDestination.Home),
        )
        assertEquals(
            MainActivityDestination.GALLERY,
            MainActivityNavigationPolicy.destinationFor(CameraRuntimeNavigationDestination.Gallery),
        )
    }

    @Test
    fun acknowledgedEffectIsNotRoutedAfterRecreation() {
        val effect = CameraRuntimeNavigationEffect(42, CameraRuntimeNavigationDestination.Home)

        assertTrue(MainActivityNavigationPolicy.shouldRoute(effect, acknowledgedEffectID = 41))
        assertFalse(MainActivityNavigationPolicy.shouldRoute(effect, acknowledgedEffectID = 42))
        assertFalse(MainActivityNavigationPolicy.shouldRoute(effect, acknowledgedEffectID = 43))
    }

    @Test
    fun activityRoutesAndAcknowledgesRuntimeEffectWithoutSnapshotReplay() {
        val source = File("src/main/java/com/camtransfer/MainActivity.kt").readText()

        assertTrue(source.contains("runtimeVM.navigationEffect.collectAsState"))
        assertTrue(source.contains("runtimeVM.acknowledgeNavigationEffect(effect.effectID)"))
        assertTrue(source.contains("rememberSaveable"))
        assertFalse(source.contains("runtimeSnapshot.galleryReady && currentScreen == Screen.CONNECT"))
    }
}

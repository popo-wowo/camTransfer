package com.camtransfer.ui

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.ControlledComposition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class GalleryThumbnailViewportTest {
    @Test
    fun initiallyEmptyGalleryAndLaterViewportChangesUseCurrentCatalog() = runTest {
        val recomposer = Recomposer(coroutineContext)
        val composition = ControlledComposition(UnitApplier(), recomposer)
        val ordered = mutableStateOf(emptyList<Int>())
        val visible = mutableStateOf(emptyList<Int>())
        val columns = mutableStateOf(2)
        var requested = emptyList<Int>()
        try {
            composition.composeContent {
                requested = rememberGalleryThumbnailViewport(ordered.value, visible.value, columns.value)
            }
            composition.applyChanges()
            assertEquals(emptyList<Int>(), requested)

            ordered.value = (100 downTo 1).toList()
            visible.value = listOf(50, 49)
            composition.invalidateAll()
            if (composition.recompose()) composition.applyChanges()
            assertEquals(listOf(50, 49, 48, 47, 46, 45, 52, 51), requested)

            ordered.value = (1..100).toList()
            visible.value = listOf(5, 6)
            composition.invalidateAll()
            if (composition.recompose()) composition.applyChanges()
            assertEquals(listOf(5, 6, 7, 8, 9, 10, 3, 4), requested)

            columns.value = 6
            composition.invalidateAll()
            if (composition.recompose()) composition.applyChanges()
            assertEquals(listOf(5, 6) + (7..18).toList() + (1..4).toList(), requested)
        } finally {
            composition.dispose()
            recomposer.close()
        }
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }
}

package com.rkbapps.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import com.rkbapps.canvas.model.DrawingState
import com.rkbapps.canvas.model.PathData
import com.rkbapps.canvas.ui.screens.drawing.DrawingContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class DrawingContentTest {

    private val stroke = PathData(id = "1", color = Color.Black, path = listOf(Offset(1f, 1f), Offset(2f, 2f)))
    private val blank = DrawingState()

    private fun DrawingState.withStroke(): DrawingState {
        val page = pages.first()
        return copy(pages = listOf(page.copy(paths = page.paths + stroke, undoStack = listOf(page.paths))))
    }

    @Test
    fun aNewStrokeIsAnUnsavedChange() {
        assertNotEquals(DrawingContent.of(blank, "a"), DrawingContent.of(blank.withStroke(), "a"))
    }

    @Test
    fun renamingIsAnUnsavedChange() {
        assertNotEquals(DrawingContent.of(blank, "a"), DrawingContent.of(blank, "b"))
    }

    @Test
    fun undoingBackToTheSavedDrawingLeavesNothingToSave() {
        val drawn = blank.withStroke()
        val page = drawn.pages.first()
        val undone = drawn.copy(
            pages = listOf(page.copy(paths = page.undoStack.last(), undoStack = emptyList(), redoStack = listOf(page.paths)))
        )
        assertEquals(DrawingContent.of(blank, "a"), DrawingContent.of(undone, "a"))
    }

    @Test
    fun toolChoicesAndTheStrokeInProgressAreNotUnsavedChanges() {
        val fiddled = blank.copy(
            selectedColor = Color.Red,
            selectedThickness = 30f,
            currentPath = stroke,
        )
        assertEquals(DrawingContent.of(blank, "a"), DrawingContent.of(fiddled, "a"))
    }

    @Test
    fun legacyStrokesAreUnsavedChanges() {
        assertNotEquals(DrawingContent.of(blank, "a"), DrawingContent.of(blank.copy(paths = listOf(stroke)), "a"))
    }
}

package com.rkbapps.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import com.rkbapps.canvas.db.DraftStore
import com.rkbapps.canvas.model.CanvasPage
import com.rkbapps.canvas.model.DrawingState
import com.rkbapps.canvas.model.PathData
import com.rkbapps.canvas.model.SavedDesign
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Drafts on a real file system, in a throwaway folder. */
class DraftStoreTest {

    private val fileSystem = FileSystem.SYSTEM
    private val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "canvas-drafts-${Random.nextLong()}"
    private val store = DraftStore(fileSystem, directory)

    @AfterTest
    fun cleanUp() = fileSystem.deleteRecursively(directory)

    private val stroke = PathData(id = "s", color = Color.Red, path = listOf(Offset(1f, 2f), Offset(3f, 4f)))

    // Ids are timestamps, with characters some file systems don't allow.
    private fun design(id: String = "2026-12-15T12:26:00.123Z", name: String = "Cat") = SavedDesign(
        id = id,
        name = name,
        state = DrawingState(
            pages = listOf(CanvasPage(id = "p", paths = listOf(stroke), undoStack = listOf(emptyList()))),
            currentPath = stroke,
        )
    )

    @Test
    fun aDraftIsReadBackWithoutItsUndoHistory() = runTest {
        store.write(design())

        val draft = store.read("2026-12-15T12:26:00.123Z")!!
        assertEquals("Cat", draft.design.name)
        assertEquals(listOf(stroke), draft.design.state.pages.single().paths)
        assertTrue(draft.design.state.pages.single().undoStack.isEmpty())
        assertNull(draft.design.state.currentPath)
    }

    @Test
    fun writingAgainReplacesTheDraft() = runTest {
        store.write(design(name = "Cat"))
        store.write(design(name = "Dog"))

        assertEquals(listOf("Dog"), store.readAll().map { it.design.name })
    }

    @Test
    fun eachDrawingHasItsOwnDraft() = runTest {
        store.write(design(id = "a", name = "A"))
        store.write(design(id = "b", name = "B"))
        store.delete("a")

        assertNull(store.read("a"))
        assertEquals(listOf("B"), store.readAll().map { it.design.name })
    }

    @Test
    fun aDamagedDraftIsDroppedInsteadOfOffered() = runTest {
        store.write(design(id = "a"))
        val file = fileSystem.list(directory).single()
        fileSystem.write(file) { writeUtf8("{ not json") }

        assertTrue(store.readAll().isEmpty())
        assertTrue(fileSystem.list(directory).isEmpty())
    }

    @Test
    fun noFolderMeansNoDrafts() = runTest {
        assertTrue(store.readAll().isEmpty())
        assertNull(store.read("a"))
    }
}

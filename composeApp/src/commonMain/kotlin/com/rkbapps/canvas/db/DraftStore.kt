package com.rkbapps.canvas.db

import androidx.compose.ui.geometry.Offset
import com.rkbapps.canvas.model.DrawingDraft
import com.rkbapps.canvas.model.DrawingState
import com.rkbapps.canvas.model.SavedDesign
import com.rkbapps.canvas.util.serializers.compactJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path

/**
 * Drafts of unsaved drawings, one file per drawing in [directory].
 *
 * A file is replaced in one step (written beside it, then moved over it), so a
 * draft is never left half-written if the app is killed while saving it.
 */
class DraftStore(
    private val fileSystem: FileSystem,
    private val directory: Path,
) {

    suspend fun write(design: SavedDesign) = withContext(Dispatchers.IO) {
        val draft = DrawingDraft(design.copy(state = design.state.withoutHistory()))
        val bytes = compactJson.encodeToString(DrawingDraft.serializer(), draft).encodeToByteArray()
        val file = fileFor(design.id)
        val temp = directory / "${file.name}.tmp"
        fileSystem.createDirectories(directory)
        fileSystem.write(temp) { write(bytes) }
        fileSystem.atomicMove(temp, file)
    }

    /** The draft of the drawing with [designId], or null when it has none. */
    suspend fun read(designId: String): DrawingDraft? = withContext(Dispatchers.IO) {
        readFile(fileFor(designId))
    }

    /** Every draft, most recent first. */
    suspend fun readAll(): List<DrawingDraft> = withContext(Dispatchers.IO) {
        val files = fileSystem.listOrNull(directory).orEmpty().filter { it.name.endsWith(EXTENSION) }
        files.mapNotNull(::readFile).sortedByDescending { it.savedAt }
    }

    suspend fun delete(designId: String) = withContext(Dispatchers.IO) {
        fileSystem.delete(fileFor(designId), mustExist = false)
    }

    /** A damaged draft can't be restored; it is removed so it isn't offered again. */
    private fun readFile(file: Path): DrawingDraft? = try {
        if (!fileSystem.exists(file)) null
        else compactJson.decodeFromString(DrawingDraft.serializer(), fileSystem.read(file) { readUtf8() })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.printStackTrace()
        fileSystem.delete(file, mustExist = false)
        null
    }

    // Drawing ids are timestamps ("2026-12-15T12:26:00.123Z"); ':' is not allowed
    // in Windows file names, so anything but letters, digits and '-' becomes '_'.
    private fun fileFor(designId: String): Path =
        directory / (designId.map { if (it.isLetterOrDigit() || it == '-') it else '_' }.joinToString("") + EXTENSION)

    private fun DrawingState.withoutHistory() = copy(
        currentPath = null,
        dragOffset = Offset.Zero,
        undoStack = emptyList(),
        redoStack = emptyList(),
        pages = pages.map { it.copy(undoStack = emptyList(), redoStack = emptyList()) },
    )

    companion object {
        const val DIRECTORY_NAME = "drafts"
        private const val EXTENSION = ".draft.json"
    }
}

package com.rkbapps.canvas.ui.screens.drawing

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.toRoute
import canvas.composeapp.generated.resources.Res
import canvas.composeapp.generated.resources.untitled_drawing
import com.rkbapps.canvas.db.DraftStore
import com.rkbapps.canvas.db.dao.DrawingDao
import com.rkbapps.canvas.db.utils.toDomain
import com.rkbapps.canvas.db.utils.toEntity
import com.rkbapps.canvas.db.utils.toPathEntities
import com.rkbapps.canvas.model.CanvasPage
import com.rkbapps.canvas.model.DrawingDraft
import com.rkbapps.canvas.model.DrawingState
import com.rkbapps.canvas.model.PathData
import com.rkbapps.canvas.model.SavedDesign
import com.rkbapps.canvas.navigation.Draw
import com.rkbapps.canvas.ui.screens.drawing.utils.PaintingStyleType
import com.rkbapps.canvas.ui.screens.drawing.utils.ShapeType
import com.rkbapps.canvas.util.ImageSharer
import com.rkbapps.canvas.util.toCanvasFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DrawingRepository(
    private val drawingDao: DrawingDao,
    private val imageSharer: ImageSharer,
    private val draftStore: DraftStore,
    saveStateHandle: SavedStateHandle
) {

    private val _state = MutableStateFlow(DrawingState())
    val state = _state.asStateFlow()

    private val _currentDesign =
        MutableStateFlow(SavedDesign(name = "", state = DrawingState()))
    val currentDesign = _currentDesign.asStateFlow()

    private val _uiState = MutableStateFlow(DrawingScreenState())
    val uiState = _uiState.asStateFlow()

    // ── Unsaved changes ───────────────────────────────────────────────────────

    /** What the drawing looked like when it was last loaded or saved. */
    private val savedContent = MutableStateFlow(DrawingContent.of(_state.value, ""))

    /**
     * True while what is on screen differs from what was last saved, so leaving
     * the screen would lose work. Tool choices, zoom and undo history don't count.
     */
    val hasUnsavedChanges: Flow<Boolean> =
        combine(_state, _currentDesign, savedContent) { state, design, saved ->
            DrawingContent.of(state, design.name) != saved
        }.distinctUntilChanged()

    // ── Init: load the drawing, and any draft of it ──────────────────────────

    /** True once the saved drawing and its draft (if any) are on screen. */
    private val isLoaded = MutableStateFlow(false)

    init {
        val draw = saveStateHandle.toRoute<Draw>()
        // A new drawing keeps its id in the saved state, so if the system closes the
        // app in the background, the drawing reopens under the same id and finds its draft.
        val designId = draw.id ?: saveStateHandle.get<String>(KEY_DESIGN_ID)
        if (designId == null) saveStateHandle[KEY_DESIGN_ID] = _currentDesign.value.id

        CoroutineScope(Dispatchers.IO).launch {
            if (designId != null) {
                delay(200.milliseconds)
                val design = drawingDao.getDesignWithPathsByStringId(designId)?.toDomain()
                if (design != null) {
                    savedContent.value = DrawingContent.of(design.state, design.name)
                    _currentDesign.update { design }
                    _state.update { design.state }
                    // Propagate legacy flag into UI state
                    _uiState.update { ui -> ui.copy(isLegacy = design.isLegacy) }
                } else {
                    // Never saved: only its draft exists.
                    _currentDesign.update { it.copy(id = designId) }
                }
            }
            if (_currentDesign.value.name.isBlank()) {
                // A new drawing starts out named in the user's language.
                val untitled = getString(Res.string.untitled_drawing)
                _currentDesign.update { it.copy(name = untitled) }
                // The default name alone is not a change worth saving.
                savedContent.update { it.copy(name = untitled) }
            }
            // A draft the same as the saved drawing has nothing to restore; syncing drops it.
            draftStore.read(_currentDesign.value.id)
                ?.takeIf { DrawingContent.of(it.design.state, it.design.name) != savedContent.value }
                ?.let(::restoreDraft)
            isLoaded.value = true
        }
    }

    // ── Drafts: unsaved work kept on disk ─────────────────────────────────────

    /** Draft writes and deletes run one at a time, so a late write can't outlive a delete. */
    private val draftLock = Mutex()

    /** Set when the user discards their changes; no draft is written after that. */
    private var isDraftDiscarded = false

    private fun restoreDraft(draft: DrawingDraft) {
        _currentDesign.update { it.copy(name = draft.design.name) }
        _state.update { draft.design.state }
        _uiState.update { it.copy(isDraftRestored = true) }
    }

    fun onDraftRestoredShown() {
        _uiState.update { it.copy(isDraftRestored = false) }
    }

    /**
     * Keeps the draft in step with the drawing for as long as the caller runs it:
     * written while there are unsaved changes, at most every [DRAFT_INTERVAL] so
     * long drawing sessions don't write constantly, and deleted once there are none.
     */
    suspend fun keepDraftUpToDate() {
        isLoaded.first { it }
        combine(_state, _currentDesign, savedContent) { state, design, _ ->
            DrawingContent.of(state, design.name)
        }
            .distinctUntilChanged()
            .conflate()
            .collect {
                syncDraft()
                delay(DRAFT_INTERVAL)
            }
    }

    /** Writes the draft now if there is unsaved work, e.g. as the app goes to the background. */
    suspend fun syncDraft() = draftLock.withLock {
        if (!isLoaded.value || isDraftDiscarded) return@withLock
        val design = _currentDesign.value
        if (DrawingContent.of(_state.value, design.name) != savedContent.value) {
            draftStore.write(design.copy(state = _state.value))
        } else {
            draftStore.delete(design.id)
        }
    }

    /** The user chose to leave without saving: the draft goes too. */
    suspend fun discardDraft() = draftLock.withLock {
        isDraftDiscarded = true
        draftStore.delete(_currentDesign.value.id)
    }

    // ── UI dialog helpers ─────────────────────────────────────────────────────

    fun showHideNameEditorDialog(value: Boolean) {
        _uiState.update { it.copy(isEditDrawingNameDialogVisible = value) }
    }

    fun showHideUnsavedChangesDialog(value: Boolean) {
        _uiState.update { it.copy(isUnsavedChangesDialogVisible = value) }
    }

    fun changeFullScreen(value: Boolean) {
        _uiState.update { it.copy(isFullScreen = value) }
    }

    fun changeEraserSelection(value: Boolean) {
        _uiState.update { it.copy(isEraserSelected = value) }
    }

    // ── Milestone 1: Zoom / Pan / Page size ──────────────────────────────────

    fun onZoomPan(zoomDelta: Float, panDelta: Offset) {
        _uiState.update {
            val newZoom = (it.zoom * zoomDelta).coerceIn(it.minZoom, it.maxZoom)
            it.copy(zoom = newZoom, panOffset = it.panOffset + panDelta)
        }
    }

    fun onResetView() {
        _uiState.update { it.copy(zoom = 1f, panOffset = Offset.Zero) }
    }

    fun onSetPageSize(width: Float, height: Float, label: String) {
        _state.update { it.copy(pageWidth = width, pageHeight = height, pageSizeLabel = label) }
        onResetView()
    }

    fun showHidePageSizePicker(visible: Boolean) {
        _uiState.update { it.copy(isPageSizePickerVisible = visible) }
    }

    // ── Milestone 2: Multi-page ───────────────────────────────────────────────

    /** Returns the page at [currentPageIndex], creating one if the list is empty. */
    private fun currentPage(): CanvasPage {
        val pages = _state.value.pages
        val idx = _uiState.value.currentPageIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        return pages.getOrElse(idx) { CanvasPage() }
    }

    private fun updateCurrentPage(transform: (CanvasPage) -> CanvasPage) {
        val idx = _uiState.value.currentPageIndex
        _state.update { s ->
            val pages = s.pages.toMutableList()
            if (pages.isEmpty()) pages.add(CanvasPage())
            val safeIdx = idx.coerceIn(0, pages.size - 1)
            pages[safeIdx] = transform(pages[safeIdx])
            s.copy(pages = pages)
        }
    }

    fun onAddPage() {
        _state.update { s ->
            val newPage = CanvasPage(backgroundColor = s.backgroundColor)
            s.copy(pages = s.pages + newPage)
        }
        // Switch to the new (last) page
        _uiState.update { it.copy(currentPageIndex = _state.value.pages.size - 1) }
        onResetView()
    }

    fun onSelectPage(index: Int) {
        val pageCount = _state.value.pages.size
        if (index in 0 until pageCount) {
            _uiState.update { it.copy(currentPageIndex = index) }
            onResetView()
        }
    }

    fun onDeletePage(index: Int) {
        val pages = _state.value.pages
        if (pages.size <= 1) return // Cannot delete the last page
        val newPages = pages.toMutableList().also { it.removeAt(index) }
        val newIndex = (index - 1).coerceAtLeast(0)
        _state.update { it.copy(pages = newPages) }
        _uiState.update { it.copy(currentPageIndex = newIndex) }
    }

    // ── Drawing ───────────────────────────────────────────────────────────────

    fun onThicknessChange(f: Float) {
        _state.update { it.copy(selectedThickness = f) }
    }

    fun onClearCanvasClick() {
        if (_uiState.value.isLegacy) {
            // Legacy path
            _state.update {
                it.copy(
                    currentPath = null,
                    paths = emptyList(),
                    undoStack = it.undoStack + listOf(it.paths),
                    redoStack = emptyList()
                )
            }
        } else {
            updateCurrentPage { page ->
                page.copy(
                    paths = emptyList(),
                    undoStack = page.undoStack + listOf(page.paths),
                    redoStack = emptyList()
                )
            }
        }
    }

    fun onSelectColor(color: Color) {
        _state.update { it.copy(selectedColor = color) }
    }

    fun onPathEnd() {
        if (_uiState.value.isLegacy) {
            onPathEndLegacy()
        } else {
            onPathEndPaged()
        }
    }

    private fun onPathEndLegacy() {
        val currentPathData = state.value.currentPath
        if (currentPathData != null) {
            _state.update {
                it.copy(
                    currentPath = null,
                    paths = it.paths + currentPathData,
                    undoStack = _state.value.undoStack + listOf(_state.value.paths),
                    redoStack = emptyList()
                )
            }
        } else if (uiState.value.isSelectionMode) {
            commitDragLegacy()
        }
    }

    private fun onPathEndPaged() {
        val currentPathData = state.value.currentPath
        if (currentPathData != null) {
            updateCurrentPage { page ->
                page.copy(
                    paths = page.paths + currentPathData,
                    undoStack = page.undoStack + listOf(page.paths),
                    redoStack = emptyList()
                )
            }
            _state.update { it.copy(currentPath = null) }
        } else if (uiState.value.isSelectionMode) {
            commitDragPaged()
        }
    }

    fun onNewPathStart() {
        val isEraser = uiState.value.isEraserSelected
        _state.update {
            it.copy(
                currentPath = PathData(
                    id = Clock.System.now().toString(),
                    color = it.selectedColor,
                    thickness = it.selectedThickness,
                    pathEffect = it.selectedPathEffect,
                    isEraser = isEraser,
                    path = emptyList(),
                    shapeType = it.selectedShapeType,
                    shapePoints = emptyList()
                )
            )
        }
    }

    fun onDraw(offset: Offset) {
        val currentPathData = state.value.currentPath ?: return
        if (currentPathData.shapeType == ShapeType.NONE) {
            _state.update {
                it.copy(currentPath = currentPathData.copy(path = currentPathData.path + offset))
            }
        } else {
            val shapePoints = if (currentPathData.shapePoints.isEmpty()) {
                listOf(offset, offset)
            } else {
                listOf(currentPathData.shapePoints.first(), offset)
            }
            _state.update {
                it.copy(currentPath = currentPathData.copy(shapePoints = shapePoints))
            }
        }
    }

    fun onPathEffectChange(pathEffect: PaintingStyleType) {
        _state.update { it.copy(selectedPathEffect = pathEffect) }
        _uiState.update { it.copy(isSelectionMode = false, selectedPathId = null) }
    }

    fun onShapeTypeChange(shapeType: ShapeType) {
        _state.update { it.copy(selectedShapeType = shapeType) }
        _uiState.update {
            it.copy(
                isEraserSelected = false,
                isSelectionMode = false,
                selectedPathId = null
            )
        }
        if (shapeType != ShapeType.NONE) changeEraserSelection(false)
    }

    fun onToggleEraser(isEraser: Boolean) {
        if (isEraser) {
            _state.update { it.copy(selectedShapeType = ShapeType.NONE) }
        }
        _uiState.update {
            it.copy(
                isEraserSelected = isEraser,
                isSelectionMode = false,
                selectedPathId = null
            )
        }
    }

    // ── Selection mode ────────────────────────────────────────────────────────

    private var hasPushedUndoForCurrentDrag = false

    fun onToggleSelectionMode(isSelection: Boolean) {
        _uiState.update {
            it.copy(
                isSelectionMode = isSelection,
                selectedPathId = if (isSelection) it.selectedPathId else null,
                isEraserSelected = if (isSelection) false else it.isEraserSelected,
                selectedShapeType = if (isSelection) ShapeType.NONE else it.selectedShapeType
            )
        }
        if (isSelection) changeEraserSelection(false)
    }

    fun onSelectPath(pathId: String?) {
        _uiState.update { it.copy(selectedPathId = pathId) }
        _state.update { it.copy(dragOffset = Offset.Zero) }
        hasPushedUndoForCurrentDrag = false
    }

    fun onDragSelectedPath(dragAmount: Offset) {
        uiState.value.selectedPathId ?: return
        if (!hasPushedUndoForCurrentDrag) {
            if (_uiState.value.isLegacy) {
                _state.update {
                    it.copy(
                        undoStack = it.undoStack + listOf(it.paths),
                        redoStack = emptyList()
                    )
                }
            } else {
                updateCurrentPage { page ->
                    page.copy(
                        undoStack = page.undoStack + listOf(page.paths),
                        redoStack = emptyList()
                    )
                }
            }
            hasPushedUndoForCurrentDrag = true
        }
        _state.update { it.copy(dragOffset = it.dragOffset + dragAmount) }
    }

    private fun commitDragLegacy() {
        val selectedId = uiState.value.selectedPathId
        val finalOffset = state.value.dragOffset
        if (selectedId != null && finalOffset != Offset.Zero) {
            _state.update { currentState ->
                val updatedPaths = currentState.paths.map { pathData ->
                    if (pathData.id == selectedId) {
                        if (pathData.shapeType == ShapeType.NONE) {
                            pathData.copy(path = pathData.path.map { it + finalOffset })
                        } else {
                            pathData.copy(shapePoints = pathData.shapePoints.map { it + finalOffset })
                        }
                    } else pathData
                }
                currentState.copy(paths = updatedPaths, dragOffset = Offset.Zero)
            }
        }
        hasPushedUndoForCurrentDrag = false
    }

    private fun commitDragPaged() {
        val selectedId = uiState.value.selectedPathId
        val finalOffset = state.value.dragOffset
        if (selectedId != null && finalOffset != Offset.Zero) {
            updateCurrentPage { page ->
                val updatedPaths = page.paths.map { pathData ->
                    if (pathData.id == selectedId) {
                        if (pathData.shapeType == ShapeType.NONE) {
                            pathData.copy(path = pathData.path.map { it + finalOffset })
                        } else {
                            pathData.copy(shapePoints = pathData.shapePoints.map { it + finalOffset })
                        }
                    } else pathData
                }
                page.copy(paths = updatedPaths)
            }
            _state.update { it.copy(dragOffset = Offset.Zero) }
        }
        hasPushedUndoForCurrentDrag = false
    }

    fun onDeleteSelectedPath() {
        val selectedId = uiState.value.selectedPathId ?: return
        _uiState.update { it.copy(selectedPathId = null) }
        if (_uiState.value.isLegacy) {
            _state.update { currentState ->
                currentState.copy(
                    paths = currentState.paths.filter { it.id != selectedId },
                    undoStack = currentState.undoStack + listOf(currentState.paths),
                    redoStack = emptyList()
                )
            }
        } else {
            updateCurrentPage { page ->
                page.copy(
                    paths = page.paths.filter { it.id != selectedId },
                    undoStack = page.undoStack + listOf(page.paths),
                    redoStack = emptyList()
                )
            }
        }
    }

    fun onBackgroundColorChange(color: Color) {
        if (_uiState.value.isLegacy) {
            _state.update { it.copy(backgroundColor = color) }
        } else {
            // Update the current page's background
            updateCurrentPage { it.copy(backgroundColor = color) }
            // Also update the state-level backgroundColor for new pages default
            _state.update { it.copy(backgroundColor = color) }
        }
    }

    // ── Undo / Redo ───────────────────────────────────────────────────────────

    fun onUndo() {
        if (_uiState.value.isLegacy) {
            val undoStack = _state.value.undoStack
            if (undoStack.isNotEmpty()) {
                val previous = undoStack.last()
                _state.value = _state.value.copy(
                    paths = previous,
                    undoStack = undoStack.dropLast(1),
                    redoStack = _state.value.redoStack + listOf(_state.value.paths)
                )
            }
        } else {
            updateCurrentPage { page ->
                if (page.undoStack.isEmpty()) return@updateCurrentPage page
                val previous = page.undoStack.last()
                page.copy(
                    paths = previous,
                    undoStack = page.undoStack.dropLast(1),
                    redoStack = page.redoStack + listOf(page.paths)
                )
            }
        }
    }

    fun onRedo() {
        if (_uiState.value.isLegacy) {
            val redoStack = _state.value.redoStack
            if (redoStack.isNotEmpty()) {
                val next = redoStack.last()
                _state.value = _state.value.copy(
                    paths = next,
                    redoStack = redoStack.dropLast(1),
                    undoStack = _state.value.undoStack + listOf(_state.value.paths)
                )
            }
        } else {
            updateCurrentPage { page ->
                if (page.redoStack.isEmpty()) return@updateCurrentPage page
                val next = page.redoStack.last()
                page.copy(
                    paths = next,
                    redoStack = page.redoStack.dropLast(1),
                    undoStack = page.undoStack + listOf(page.paths)
                )
            }
        }
    }

    // ── Persistence ───────────────────────────────────────────────────────────

    suspend fun saveDesign(drawingState: DrawingState, name: String) {
        // Strip undo/redo from all pages before saving
        val cleanPages = drawingState.pages.map { it.copy(undoStack = emptyList(), redoStack = emptyList()) }
        val current = _currentDesign.value.copy(
            name = name,
            state = drawingState.copy(
                pages = cleanPages,
                undoStack = emptyList(),
                redoStack = emptyList()
            )
        )

        val newDbId = drawingDao.upsertDesignWithPaths(current.toEntity(), current.toPathEntities())
        _currentDesign.update { current.copy(pId = newDbId) }
        // Strokes drawn while the save ran are still unsaved: compare against the snapshot.
        savedContent.value = DrawingContent.of(drawingState, name)
        // Saved, so the draft is no longer needed (or still is, if more was drawn meanwhile).
        syncDraft()
    }

    /**
     * The drawing as it is on screen — saved or not — packed as a Canvas file.
     * Paged drawings only.
     */
    suspend fun buildCanvasFile(): ByteArray = withContext(Dispatchers.Default) {
        _currentDesign.value.copy(state = _state.value).toCanvasFile()
    }

    fun updateDrawingName(name: String) {
        _currentDesign.update { it.copy(name = name) }
    }

    fun onShareDrawing() {
        imageSharer.shareDrawing(
            drawingState = state.value,
            fileName = currentDesign.value.name,
            isLegacy = _uiState.value.isLegacy,
            currentPageIndex = _uiState.value.currentPageIndex,
        )
    }

    fun onSaveAsImage() {
        imageSharer.saveDrawing(
            drawingState = state.value,
            fileName = currentDesign.value.name,
            isLegacy = _uiState.value.isLegacy,
            currentPageIndex = _uiState.value.currentPageIndex,
        )
    }

    companion object {
        private const val KEY_DESIGN_ID = "designId"
        private val DRAFT_INTERVAL = 2.seconds
    }
}

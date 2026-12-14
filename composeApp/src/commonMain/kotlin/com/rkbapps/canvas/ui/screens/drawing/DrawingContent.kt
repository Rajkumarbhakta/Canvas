package com.rkbapps.canvas.ui.screens.drawing

import androidx.compose.ui.graphics.Color
import com.rkbapps.canvas.model.CanvasPage
import com.rkbapps.canvas.model.DrawingState
import com.rkbapps.canvas.model.PathData

/**
 * The part of a drawing that is lost if the user leaves without saving: its
 * name, page size and what is drawn. Two drawings with equal content need no save.
 *
 * Left out on purpose: the selected tool, colour and width, the stroke being
 * drawn, and undo/redo history — none of them is work the user would miss.
 */
internal data class DrawingContent(
    val name: String,
    val pageWidth: Float,
    val pageHeight: Float,
    val pageSizeLabel: String,
    val pages: List<CanvasPage>,
    /** Legacy drawings keep their strokes here instead of in [pages]. */
    val paths: List<PathData>,
    val backgroundColor: Color,
) {
    companion object {
        fun of(state: DrawingState, name: String) = DrawingContent(
            name = name,
            pageWidth = state.pageWidth,
            pageHeight = state.pageHeight,
            pageSizeLabel = state.pageSizeLabel,
            pages = state.pages.map { it.copy(undoStack = emptyList(), redoStack = emptyList()) },
            paths = state.paths,
            backgroundColor = state.backgroundColor,
        )
    }
}

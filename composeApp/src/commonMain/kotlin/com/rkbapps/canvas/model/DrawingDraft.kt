package com.rkbapps.canvas.model

import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Unsaved work on one drawing, kept on disk so it survives the app being closed
 * or killed. [design] carries the drawing's id, so a draft of a saved drawing is
 * restored onto it, and a draft of a never-saved drawing becomes that drawing.
 */
@Serializable
data class DrawingDraft(
    val design: SavedDesign,
    val savedAt: Instant = Clock.System.now(),
)

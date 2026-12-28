package dev.insight.diff.walk.ui

import com.intellij.ui.JBColor
import dev.insight.diff.walk.HunkStatus
import dev.insight.diff.walk.WalkRelation
import java.awt.Color

internal val WALK_CANVAS_BACKGROUND = JBColor(0xF2F3F5, 0x1E1F22)
internal val WALK_NOTE_BACKGROUND = JBColor(0xFFF8E1, 0x3A3524)
internal val WALK_NOTE_BORDER = JBColor(0xE0C46C, 0x8C7A3C)

/** Step chips on hunk cards: the note colour, dark enough for text. */
internal val WALK_STEP_CHIP = JBColor(0xA0822A, 0xC8AE5C)
internal val WALK_FOCUS_BORDER = JBColor(0x3574F0, 0x548AF7)
internal val WALK_STEP_EDGE = JBColor(0x9A9A9A, 0x7A7A7A)
internal val WALK_SKETCH_TEXT = JBColor(0xC0C0C0, 0x606060)
internal val WALK_ADDED = JBColor(0xDDF5E3, 0x2D4535)
internal val WALK_REMOVED = JBColor(0xF9DEDE, 0x4D3134)

internal fun walkStatusColor(status: HunkStatus): Color =
    when (status) {
        HunkStatus.LINKED -> JBColor(0x3F9E5A, 0x5FB878)
        HunkStatus.COVERED -> JBColor(0x5A9BD5, 0x4F86B0)
        HunkStatus.STANDALONE -> JBColor(0x9575CD, 0x8E7CC3)
        HunkStatus.UNLINKED -> JBColor(0xE0902A, 0xC08A2A)
        HunkStatus.PENDING -> JBColor(0xA8A8A8, 0x5E5E5E)
    }

internal fun walkRelationColor(relation: WalkRelation): Color =
    when (relation) {
        WalkRelation.CAUSES -> JBColor(0x3574F0, 0x548AF7)
        WalkRelation.SAME_EDIT -> JBColor(0x8A6FC9, 0x9D86D9)
        WalkRelation.TESTS -> JBColor(0x2E9E59, 0x57B579)
        WalkRelation.DOCUMENTS -> JBColor(0xC77D1A, 0xD69A45)
        WalkRelation.RELATED -> JBColor(0x8C8C8C, 0x9A9A9A)
    }

internal fun walkWithAlpha(
    color: Color,
    alpha: Int,
): Color = Color(color.red, color.green, color.blue, alpha.coerceIn(0, 255))

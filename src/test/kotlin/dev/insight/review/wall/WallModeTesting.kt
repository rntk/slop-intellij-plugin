package dev.insight.review.wall

import com.intellij.ide.util.PropertiesComponent
import dev.insight.codereview.CODE_WALL_LABELS
import dev.insight.diff.DIFFS_WALL_LABELS
import dev.insight.settings.PreferenceKeys

/** Walls save the mode a test switches to in application properties; tests that switch it call this so the next starts in Cards. */
internal fun resetSavedWallModes() {
    listOf(DIFFS_WALL_LABELS, CODE_WALL_LABELS).forEach { PropertiesComponent.getInstance().unsetValue(PreferenceKeys.wallMode(it.id)) }
}

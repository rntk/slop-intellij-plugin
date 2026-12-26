package dev.insight.review.ui

import java.awt.event.KeyEvent

/**
 * The buttons of a Tree row, listed from its right end leftwards, with the [key] that runs each on the cursor row and
 * the id of that key's binding. [TreeBoardGeometry] says which a row has, and where.
 */
internal enum class TreeRowAction(
    val key: Int? = null,
    val bindingId: String? = null,
) {
    CONNECTIONS(KeyEvent.VK_C, "charts-tree-connections"),
    FOCUS(KeyEvent.VK_F, "charts-tree-focus"),
    BRIEF(KeyEvent.VK_S, "charts-tree-briefs"),
    SUMMARY(KeyEvent.VK_D, "charts-tree-summary"),
    PREVIEW(KeyEvent.VK_P, "charts-tree-preview"),

    /** Marking viewed has no key, and its button shows on every row that has files. */
    VIEWED,
}

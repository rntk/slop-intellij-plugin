package dev.insight.review.ui

import dev.insight.review.ReviewLineChart
import dev.insight.review.ReviewTreeBoard
import dev.insight.review.TreeBoardGroupHighlight
import dev.insight.review.TreeBoardNode
import dev.insight.review.TreeRailCard
import dev.insight.review.TreeRailModel

/**
 * Whether the Topic or Group rail shows, which card is hovered and selected, and the rows the active card lights up.
 * The panel refreshes the board after a change.
 */
internal class TreeRailSelection(
    private val model: TreeRailModel?,
    private val remembered: TreeBoardViewState,
    /** Whether the board has a rail to show at all. */
    private val hasRail: () -> Boolean,
) {
    var visible: Boolean = remembered.showRail
        private set
    var hovered: TreeRailCard? = null
        private set
    var selectedKey: String? = remembered.selectedRailKey?.takeIf { model?.cardByKey(it) != null }
        private set
    var highlight: TreeBoardGroupHighlight? = null
        private set

    val isShown: Boolean get() = visible && hasRail()
    val fileOrder: Map<String, Int> get() = if (isShown) model?.fileOrder.orEmpty() else emptyMap()
    val hoveredCard: TreeRailCard? get() = hovered?.takeIf { isShown }
    val selectedCard: TreeRailCard? get() = if (isShown) model?.cardByKey(selectedKey) else null

    /** The hovered card, or else the selected one, while the rail shows. */
    val activeCard: TreeRailCard? get() = if (isShown) hovered ?: model?.cardByKey(selectedKey) else null

    /** Shows or hides the rail, dropping the hover. */
    fun show(visible: Boolean) {
        this.visible = visible
        hovered = null
        remembered.showRail = visible
    }

    /** True when the hover changed. */
    fun hover(card: TreeRailCard?): Boolean {
        if (hovered == card) return false
        hovered = card
        return true
    }

    /** True when the selection changed. */
    fun select(key: String?): Boolean {
        if (selectedKey == key) return false
        selectedKey = key
        remembered.selectedRailKey = key
        return true
    }

    fun updateHighlight(
        board: ReviewTreeBoard,
        filesUnder: (String) -> List<String>,
    ) {
        highlight = activeCard?.let { board.highlightFiles(it.files, filesUnder) }
    }

    /** The cards holding the file, or any file under the directory, of [node]. */
    fun matchingKeys(
        node: TreeBoardNode?,
        filesUnder: (String) -> List<String>,
    ): Set<String> {
        val model = model ?: return emptySet()
        if (node == null) return emptySet()
        return when {
            node.entry.kind == ReviewLineChart.Kind.FILE -> model.matchingCardKeys(node.entry.path)
            node.entry.directory -> model.matchingCardKeysForFiles(filesUnder(node.entry.path))
            else -> emptySet()
        }
    }
}

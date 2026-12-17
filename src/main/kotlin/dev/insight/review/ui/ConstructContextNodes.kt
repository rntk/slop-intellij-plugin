package dev.insight.review.ui

import dev.insight.review.SummaryKind
import dev.insight.review.SummaryNode
import dev.insight.review.constructs.ConstructDirectoryNode
import dev.insight.review.constructs.ConstructFileNode
import dev.insight.review.constructs.FileConstructs
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

/** Every file with constructs beneath [node], in the tree's order. */
internal fun constructDirectoryFiles(node: ConstructDirectoryNode): List<FileConstructs> =
    node.children.flatMap { child ->
        when (child) {
            is ConstructDirectoryNode -> constructDirectoryFiles(child)
            is ConstructFileNode -> listOf(child.file)
        }
    }

/** A directory summary node for the folder [path] holding [files], so the Context picker can offer the folder as a scope. */
internal fun directoryContextNode(
    path: String,
    label: String,
    files: List<String>,
): SummaryNode =
    SummaryNode(
        id = 0,
        kind = SummaryKind.DIRECTORY,
        path = path,
        label = label,
        parent = null,
        children = emptyList(),
        files = files,
        key = "dir:$path",
        identity = "dir:$path",
    )

/**
 * Shows this menu at [x], [y] of [owner] and runs its Context… item, for a keyboard shortcut that asks for the picker of a
 * row whose menu starts with it. The menu is closed again at once; the item needs it only as the picker's owner.
 */
internal fun JPopupMenu.runContextItem(
    owner: JComponent,
    x: Int,
    y: Int,
) {
    val item = components.filterIsInstance<JMenuItem>().firstOrNull { it.name == "summary-action:Context" } ?: return
    show(owner, x, y)
    item.doClick(0)
    isVisible = false
}

/** What the Answers tab needs to offer Context… for an occurrence or file, as the Browse tab does. */
internal class ConstructContextHost(
    val openOnCanvas: ((SummaryNode) -> Unit)? = null,
    val openOnWall: ((List<dev.insight.review.ReviewSource>, String) -> Unit)? = null,
    val reviewDestinations: () -> Map<dev.insight.context.ReviewDestination, () -> Unit> = { emptyMap() },
    val summaryActions: dev.insight.context.ContextSummaryActions? = null,
)

/** Shows the menu [menu] makes for a right-click on [component], and consumes the click. */
internal fun installContextPopup(
    component: JComponent,
    menu: (com.intellij.ui.awt.RelativePoint) -> JPopupMenu?,
) {
    component.addMouseListener(
        object : java.awt.event.MouseAdapter() {
            override fun mousePressed(e: java.awt.event.MouseEvent) = popup(e)

            override fun mouseReleased(e: java.awt.event.MouseEvent) = popup(e)

            private fun popup(e: java.awt.event.MouseEvent) {
                if (!e.isPopupTrigger) return
                menu(
                    com.intellij.ui.awt
                        .RelativePoint(e),
                )?.takeIf { it.componentCount > 0 }?.show(component, e.x, e.y)
                e.consume()
            }
        },
    )
}

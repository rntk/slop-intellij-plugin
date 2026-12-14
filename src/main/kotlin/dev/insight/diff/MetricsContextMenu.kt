package dev.insight.diff

import com.intellij.openapi.project.Project
import com.intellij.ui.awt.RelativePoint
import dev.insight.context.ContextPick
import dev.insight.context.prepareContextPicker
import dev.insight.review.ui.addReviewContextItem
import java.awt.Point
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPopupMenu

/**
 * What a hand-drawn Diff Metrics chart asks of its host for one of its items: the [item], where to anchor the popup, and whether to
 * open the Context picker straight away (the picker's shortcut) rather than a menu offering "Context…" (right-click, menu key).
 */
internal typealias ContextRequest<T> = (item: T, at: RelativePoint, picker: Boolean) -> Unit

/** Calls [request] with the item under a right-click (or the platform's popup gesture) on this component. */
internal fun <T : Any> JComponent.onContextClick(
    itemAt: (Point) -> T?,
    request: ContextRequest<T>,
) {
    addMouseListener(
        object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = trigger(e)

            override fun mouseReleased(e: MouseEvent) = trigger(e)

            private fun trigger(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val item = itemAt(e.point) ?: return
                e.consume()
                request(item, RelativePoint(e), false)
            }
        },
    )
}

/** Shows the popup menu holding "Context…" for [prepare], or opens the picker directly when [picker]. */
internal fun showContextRequest(
    project: Project,
    at: RelativePoint,
    picker: Boolean,
    prepare: () -> ContextPick?,
) {
    val owner = at.component as? JComponent ?: return
    if (picker) {
        prepareContextPicker(project, owner, at, prepare)
        return
    }
    val menu = JPopupMenu()
    addReviewContextItem(menu, project, at, prepare)
    menu.show(owner, at.point.x, at.point.y)
}

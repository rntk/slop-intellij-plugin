package dev.insight.testing

import dev.insight.review.ui.NoteCanvas
import java.awt.Component
import java.awt.Container

/** Every component below [root], depth first; [root] itself is not included. */
internal fun descendants(root: Component): List<Component> = (root as? Container)?.components.orEmpty().flatMap(::selfAndDescendants)

/** [root] and every component below it, depth first. */
internal fun selfAndDescendants(root: Component): List<Component> = listOf(root) + descendants(root)

/** Like [descendants], but every [NoteCanvas] on the way contributes the editor pages of all its tabs instead of its own children. */
internal fun pageDescendants(root: Component): List<Component> {
    val children = if (root is NoteCanvas) root.pageKeys.map(root::editorPage) else (root as? Container)?.components.orEmpty().toList()
    return children.flatMap { listOf(it) + pageDescendants(it) }
}

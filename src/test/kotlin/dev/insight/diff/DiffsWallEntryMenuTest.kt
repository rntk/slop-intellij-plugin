package dev.insight.diff

import dev.insight.review.buildSummaryTree
import dev.insight.review.ui.ChangeSummaryActions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities

class DiffsWallEntryMenuTest {
    @Test
    fun entryMenuCarriesTheWallAloneAndBeforeOtherActions() =
        SwingUtilities.invokeAndWait {
            val label = "Open on diffs wall"
            val tree =
                buildSummaryTree(
                    listOf("src/a.kt", "src/nested/b.kt").map {
                        ReviewFile(it, "/repo/$it", null, "modified", "-old\n+new\n", "1")
                    },
                )
            val opened = mutableListOf<Pair<String, String>>()
            val actions = ChangeSummaryActions({}, {}, {}, {}, toChat = {}, openOnWall = { opened += it.identity to it.path })
            val directory = tree.nodes.single { it.identity == "directory:src" }

            for (node in tree.nodes) {
                val popup = JPopupMenu()
                actions.addEntryItems(popup, node)
                val entries = popup.components.filterIsInstance<JMenuItem>()
                val wall = entries.filter { it.text == label }
                assertEquals(node.identity, if (node.file == null) 1 else 0, wall.size)
                wall.forEach { assertEquals("summary-action:$label", it.name) }

                if (node == directory) {
                    assertEquals(listOf(label, "To Chat"), entries.map { it.text })
                    wall.single().doClick(0)
                }
            }
            assertEquals(listOf("directory:src" to "src"), opened)

            val wallOnly = JLabel()
            ChangeSummaryActions({}, {}, {}, {}, openOnWall = {}).installEntryMenu(wallOnly, directory)
            assertEquals(label, (wallOnly.componentPopupMenu.components.single() as JMenuItem).text)

            val noActions = JLabel()
            ChangeSummaryActions({}, {}, {}, {}).installEntryMenu(noActions, tree.root)
            assertNull(noActions.componentPopupMenu)
        }
}

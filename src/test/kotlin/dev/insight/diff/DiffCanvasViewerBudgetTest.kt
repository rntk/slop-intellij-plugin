package dev.insight.diff

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.callgraph.LineChange
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ui.SnapshotCanvasCards
import dev.insight.review.ui.SourceCanvasActions
import dev.insight.review.ui.addTestPeer
import java.awt.Component
import java.awt.Container
import javax.swing.JPanel

class DiffCanvasViewerBudgetTest : BasePlatformTestCase() {
    fun testReleasesTheLeastRecentlyShownViewerButNeverOneOnScreen() {
        val files = (0..9).map(::file)
        val cards = DiffCanvasCards({}, project).apply { content = DiffCanvasContent(diffs = files) }
        val snapshots = SnapshotCanvasCards({}, {}, {}, SourceCanvasActions(), ReviewVocabulary.DIFF, project, 1.0)
        Disposer.register(testRootDisposable, cards)
        Disposer.register(testRootDisposable, snapshots)
        val create = cards.trailingCards(snapshots)
        val root = JPanel()
        val tabs = mutableListOf<JPanel>()

        fun open(index: Int) {
            val card = create.getValue(files[index].diffKey)()
            card.isVisible = false
            tabs += card
            root.add(card)
        }

        fun visit(index: Int) {
            tabs[index].isVisible = true
            tabs[index].isVisible = false
        }

        fun released() = tabs.indices.filter { index -> descendants(tabs[index]).none { it is DiffFileEditor } }

        addTestPeer(root, testRootDisposable)
        (0..7).forEach(::open)
        assertEquals(emptyList<Int>(), released())

        // Revisiting the oldest viewer makes it recent, so the next oldest goes.
        visit(0)
        open(8)
        assertEquals(listOf(1), released())

        // Viewer 2 stays on screen while every other one is shown after it.
        tabs[2].isVisible = true
        listOf(3, 4, 5, 6, 7, 0, 8).forEach(::visit)
        open(9)
        assertEquals(listOf(1, 3), released())

        // A released viewer comes back when its card is shown.
        visit(3)
        assertFalse(3 in released())
        assertFalse(2 in released())
    }

    private fun file(index: Int): ReviewFile {
        val before = "old $index\n"
        val after = "new $index\n"
        val name = "File$index.txt"
        val patch = reviewPatch(before, after, listOf(LineChange(0, 1, 0, 1)))
        return ReviewFile(name, "/$name", null, "modified", patch, name, before, after)
    }

    private fun descendants(component: Container): List<Component> =
        component.components.flatMap { listOf(it) + if (it is Container) descendants(it) else emptyList() }
}

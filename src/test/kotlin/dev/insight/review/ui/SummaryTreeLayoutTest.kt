package dev.insight.review.ui

import dev.insight.model.SummaryKind
import dev.insight.review.SummaryNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.Dimension
import java.awt.Point
import java.awt.Rectangle

/** The Tree view's layout, keyboard moves, folds, transitions and texts, without the panel. */
class SummaryTreeLayoutTest {
    private val owner = SummaryNode(0, SummaryKind.DIRECTORY, "", "", null, emptyList(), emptyList(), "", "")

    private fun node(
        key: String,
        vararg children: SummaryLinkNode,
    ) = SummaryLinkNode(key, key, owner, children = children.toList())

    private fun file(key: String) = SummaryLinkNode(key, key, owner, file = true)

    /** root > a > (a1, a2 a file), b > b1 */
    private val a1 = node("a1")
    private val a2 = file("a2")
    private val a = node("a", a1, a2)
    private val b = node("b", node("b1"))
    private val root = node("root", a, b)

    private fun layout(
        folded: Set<String> = emptySet(),
        viewer: SummaryTreeViewerSize? = null,
    ) = summaryTreeLayout(
        root,
        SummaryTreeSpacing(edge = 10, column = 50, gap = 5),
        { node, _ -> node.key in folded },
        { Dimension(100, 20) },
        { part -> viewer.takeIf { part.node.file && !part.folded } },
    )

    @Test fun testPartsStandInColumnsCenteredBesideTheirChildren() {
        val layout = layout()
        assertEquals(listOf("root", "a", "a1", "a2", "b", "b1"), layout.parts.map { it.node.key })
        assertEquals(listOf("a1", "a2", "a", "b1", "b", "root"), layout.targets.keys.toList())
        assertEquals(Rectangle(310, 10, 100, 20), layout.targets["a1"])
        assertEquals(Rectangle(310, 35, 100, 20), layout.targets["a2"])
        assertEquals(Rectangle(160, 22, 100, 20), layout.targets["a"])
        assertEquals(Rectangle(160, 60, 100, 20), layout.targets["b"])
        assertEquals(Rectangle(10, 35, 100, 20), layout.targets["root"])
        assertEquals(Dimension(410, 80), layout.extent)
        assertEquals("a", layout.parents["a2"])
        assertNull(layout.parents["root"])
    }

    @Test fun testADockedViewerPushesLaterPartsDownAndAMovedOneOnlyExtendsTheCanvas() {
        val docked = layout(viewer = SummaryTreeViewerSize(Dimension(300, 200), null))
        assertEquals(Rectangle(460, 35, 300, 200), docked.viewers["a2"])
        assertEquals(240, docked.targets.getValue("b").y)
        assertEquals(Dimension(760, 260), docked.extent)

        val moved = layout(viewer = SummaryTreeViewerSize(Dimension(300, 200), Point(500, 400)))
        assertEquals(Rectangle(500, 400, 300, 200), moved.viewers["a2"])
        assertEquals(layout().targets, moved.targets)
        assertEquals(Dimension(800, 600), moved.extent)
    }

    @Test fun testTheCursorStepsInReadingOrderAndStopsAtTheEnds() {
        val layout = layout()
        assertEquals("root", SummaryTreeCursor(layout, null).step(1))
        assertEquals("b", SummaryTreeCursor(layout, "a2").step(1))
        assertNull(SummaryTreeCursor(layout, "b1").step(1))
        assertNull(SummaryTreeCursor(layout, "root").step(-1))
        assertNull(SummaryTreeCursor(SummaryTreeLayout(), null).step(1))
    }

    @Test fun testTheCursorMovesVerticallyAcrossBranchesAtItsDepth() {
        val layout = layout()
        assertEquals("b1", SummaryTreeCursor(layout, "a2").vertical(1))
        assertEquals("a1", SummaryTreeCursor(layout, "a2").vertical(-1))
        assertNull(SummaryTreeCursor(layout, "root").vertical(1))
        assertEquals("root", SummaryTreeCursor(layout, "gone").vertical(1))
    }

    @Test fun testLeftAndRightFoldBeforeTheyMove() {
        val layout = layout(folded = setOf("b"))
        assertEquals("a", (SummaryTreeCursor(layout, "a").left() as SummaryTreeMove.Toggle).part.node.key)
        assertEquals(SummaryTreeMove.Frame("a1"), SummaryTreeCursor(layout, "a").right())
        assertEquals("b", (SummaryTreeCursor(layout, "b").right() as SummaryTreeMove.Toggle).part.node.key)
        assertEquals(SummaryTreeMove.Frame("root"), SummaryTreeCursor(layout, "b").left())
        assertEquals(SummaryTreeMove.Frame("a"), SummaryTreeCursor(layout, "a1").left())
        assertNull(SummaryTreeCursor(layout, "a1").right())
    }

    @Test fun testFoldsFollowTheLevelUntilAPartIsToggled() {
        val state = ChangeSummariesViewState()
        val folds = SummaryTreeFolds(root, state)
        assertEquals(2, folds.levels)
        folds.showLevel(1)
        assertFalse(folds.isFolded(root, 0))
        assertTrue(folds.isFolded(a, 1))
        assertEquals(1, folds.level())

        folds.toggle(a, folded = true)
        assertFalse(folds.isFolded(a, 1))
        folds.toggle(b, folded = true)
        assertEquals(2, folds.level())
        folds.showLevel(1)
        assertTrue(folds.isFolded(a, 1))

        folds.unfoldAll(a, withSource = false)
        assertTrue(folds.isFolded(a2, 2))
        folds.unfoldAll(a, withSource = true)
        assertFalse(folds.isFolded(a2, 2))
    }

    @Test fun testOpeningARouteKeepsItsHiddenSiblingsFolded() {
        val state = ChangeSummariesViewState().apply { treeLevel = 2 }
        state.treeFolded += "root"
        val folds = SummaryTreeFolds(root, state)
        assertEquals("a2", folds.openRoutes(setOf("root", "a", "a2"), withSource = true))
        assertFalse(folds.isFolded(root, 0))
        assertFalse(folds.isFolded(a, 1))
        assertFalse(folds.isFolded(a2, 2))
        assertTrue(folds.isFolded(b, 1))
    }

    private fun view(
        layout: SummaryTreeLayout,
        view: Rectangle = Rectangle(0, 0, 200, 100),
    ) = SummaryTreeView(layout.targets, view, layout.extent)

    @Test fun testNoTransitionWhenNothingMoves() {
        val layout = layout()
        val at = Point(5, 5)
        assertNull(summaryTreeTransition(view(layout), layout.targets.keys, layout, layout(), layout.extent, null))
        assertNull(summaryTreeTransition(view(layout), layout.targets.keys, layout, layout(), layout.extent, at to at))
        assertNotNull(summaryTreeTransition(view(layout), layout.targets.keys, layout, layout(), layout.extent, at to Point()))
    }

    @Test fun testFoldingSendsPartsIntoTheirAncestorAndUnfoldingBringsThemOut() {
        val open = layout()
        val closed = layout(folded = setOf("a"))
        val folding = summaryTreeTransition(view(open), open.targets.keys, open, closed, closed.extent, null)!!
        val into = closed.targets.getValue("a").location
        assertEquals(listOf("a1", "a2"), folding.leaving.map { it.key })
        assertEquals(listOf(into, into), folding.leaving.map { it.to })
        assertEquals(emptySet<String>(), folding.appearing)
        assertEquals(
            mapOf("a" to 1.0, "b" to 1.0, "b1" to 1.0, "a1" to 0.75, "a2" to 0.75),
            folding.edgesAt(0.25).associate { it.child to it.alpha },
        )
        assertEquals(open.extent, folding.extentAt(0.0))
        assertEquals(closed.extent, folding.extentAt(1.0))

        val unfolding = summaryTreeTransition(view(closed), closed.targets.keys, closed, open, open.extent, null)!!
        assertEquals(setOf("a1", "a2"), unfolding.appearing)
        assertEquals(into, unfolding.from["a1"])
        assertEquals(0.25, unfolding.edgesAt(0.25).single { it.child == "a1" }.alpha, 0.0)
    }

    @Test fun testTheViewScrollsAlongTheRevealElseFollowsItsAnchor() {
        val open = layout()
        val closed = layout(folded = setOf("a"))
        val port = Dimension(50, 20)
        val reveal = Point(0, 0) to Point(100, 40)
        val revealing = summaryTreeTransition(view(closed), closed.targets.keys, closed, open, open.extent, reveal)!!
        assertEquals(Point(50, 20), revealing.viewAt(0.5, open.targets, port))

        // Only the root is in view, 5 pixels right of the viewport's corner and level with it.
        val corner = Rectangle(5, closed.targets.getValue("root").y, 50, 20)
        val following = summaryTreeTransition(view(closed, corner), closed.targets.keys, closed, open, open.extent, null)!!
        assertEquals(Point(5, open.targets.getValue("root").y), following.viewAt(1.0, open.targets, port))

        val nowhere = Rectangle(2000, 2000, 50, 20)
        assertNull(
            summaryTreeTransition(view(closed, nowhere), closed.targets.keys, closed, open, open.extent, null)!!
                .viewAt(1.0, open.targets, port),
        )
    }

    @Test fun testLiveViewersArePinnedThenNearestThenInTreeOrder() {
        val bounds = (0..4).associate { "f$it" to Rectangle(0, it * 100, 50, 50) }
        assertEquals(setOf("f0", "f3", "f4"), liveSummaryViewers(bounds, setOf("f0"), Point(25, 420), 3))
        assertEquals(setOf("f4", "f0", "f1"), liveSummaryViewers(bounds, setOf("f4"), null, 3))
    }

    @Test fun testLabelTextStaysPlainOnlyWhenShortAndAlone() {
        fun text(
            node: SummaryLinkNode,
            folded: Boolean = false,
            cloud: String? = null,
        ) = summaryTreeLabelText(node, folded, cloud, Color.RED, 330)
        assertEquals("a1", text(a1))
        assertEquals("▾ a", text(a))
        assertEquals("▸ a", text(a, folded = true))
        assertEquals("<html><div>▾ <b>x&lt;y</b><br>a</div></html>", text(a.copy(heading = "x<y")))
        assertEquals("<html><div>▾ <i>a</i></div></html>", text(a, cloud = "<i>a</i>"))
        val long = "w".repeat(61)
        assertEquals("<html><div style='width:330px'>$long</div></html>", text(a1.copy(text = long)))
        val deep = a1.copy(owner = owner.copy(path = "p".repeat(60)))
        assertTrue(text(deep).contains("<font color='#ff0000'>…${"p".repeat(47)}</font>"))
    }
}

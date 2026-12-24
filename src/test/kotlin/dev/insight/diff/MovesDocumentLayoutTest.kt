package dev.insight.diff

import dev.insight.review.ui.DocumentCamera
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.geom.Rectangle2D

class MovesDocumentLayoutTest {
    private fun cameras(
        source: Double,
        target: Double,
        zoom: Double = 1.0,
    ) = MovesCameras(DocumentCamera(zoom, 0.0, source), DocumentCamera(zoom, 0.0, target))

    private val last: (MoveSide) -> Double = { if (it == MoveSide.SOURCE) 1000.0 else 300.0 }

    private fun MovesCameras.scroll(
        dy: Double,
        together: Boolean = true,
        side: MoveSide = MoveSide.SOURCE,
    ) = MovesScrolling.scroll(this, side, dy, together, last)

    @Test
    fun testScrollingTogetherRestoresTheAlignmentAfterOneDocumentHitItsEnd() {
        val start = cameras(100.0, 50.0)
        val past = start.scroll(600.0)
        val shown = MovesScrolling.shown(past, last)
        assertEquals(700.0, shown.source.y, 0.0)
        assertEquals("The shorter document stops at its end", 300.0, shown.target.y, 0.0)
        assertEquals(start, MovesScrolling.shown(past.scroll(-600.0), last))
        assertEquals("From either pane", start, past.scroll(-600.0, side = MoveSide.TARGET))
    }

    @Test
    fun testScrollingTogetherStopsWhereBothDocumentsEnd() {
        val end = cameras(100.0, 50.0).scroll(5000.0)
        assertEquals(1000.0, end.source.y, 0.0)
        assertEquals(950.0, end.target.y, 0.0)
        assertEquals("No dead scrolling on the way back", 990.0, end.scroll(-10.0).source.y, 0.0)
        val top = cameras(100.0, 50.0).scroll(-5000.0)
        assertEquals(0.0, top.source.y, 0.0)
        assertEquals(-50.0, top.target.y, 0.0)
    }

    @Test
    fun testScrollingApartMovesOneDocumentInsideItsEnds() {
        val moved = cameras(100.0, 50.0).scroll(5000.0, together = false, side = MoveSide.TARGET)
        assertEquals(cameras(100.0, 300.0), moved)
    }

    @Test
    fun testZoomingAroundAPointKeepsBothDocumentsAligned() {
        val before = cameras(500.0, 200.0)
        val after = MovesScrolling.zoom(before, 0.0, 240.0, 0.5)
        assertEquals(500.0 + 240 - 480, after.source.y, 1e-9)
        assertTrue(MovesAlignment.isAligned(before, 600.0, 300.0))
        assertTrue(MovesAlignment.isAligned(after, 600.0, 300.0))
        assertFalse(MovesAlignment.isAligned(after, 600.0, 302.0))
    }

    @Test
    fun testAligningUsesThePreferredHeightUnlessADocumentTopIsHigher() {
        val now = cameras(0.0, 0.0, zoom = 0.25)
        val free = MovesAlignment.align(now, source = 900.0, target = 700.0, preferred = 200.0, zoom = 1.0)
        assertEquals(200.0, 900 - free.source.y, 1e-9)
        assertEquals(200.0, 700 - free.target.y, 1e-9)
        // The source block starts 40 pixels into its file, so neither may stand lower than that.
        val top = MovesAlignment.align(now, source = 40.0, target = 700.0, preferred = 200.0, zoom = 2.0)
        assertEquals(0.0, top.source.y, 1e-9)
        assertEquals(80.0, (700 - top.target.y) * 2, 1e-9)
    }

    @Test
    fun testTheRowTheReaderLooksAtKeepsItsHeight() {
        assertEquals(300.0, MovesAlignment.preferredY(300.0, 340.0, 1.0, 30.0, 500.0), 1e-9)
        assertEquals("Zooming grows the block around the pointer", 220.0, MovesAlignment.preferredY(300.0, 340.0, 3.0, 30.0, 500.0), 1e-9)
        assertEquals("Clear of the sticky header", 30.0, MovesAlignment.preferredY(-900.0, 340.0, 1.0, 30.0, 500.0), 1e-9)
        assertEquals("Room for the block below", 500.0, MovesAlignment.preferredY(700.0, null, 1.0, 30.0, 500.0), 1e-9)
        assertEquals("A view too low for its header", 30.0, MovesAlignment.preferredY(700.0, null, 1.0, 30.0, -5.0), 1e-9)
    }

    @Test
    fun testFlightsShareZoomAndProgressAndEndExactly() {
        val from = cameras(0.0, 4000.0)
        for (to in listOf(cameras(3000.0, 100.0), cameras(3000.0, 100.0, zoom = 0.25), cameras(10.0, 4010.0))) {
            val flight = MovesFlight(from, to, 800.0, 600.0)
            assertSame(from, flight.at(0.0))
            assertSame(to, flight.at(1.0))
            assertTrue(flight.durationMs in 200.0..700.0)
            for (step in 1..9) {
                val at = flight.at(step / 10.0)
                assertEquals(at.source.zoom, at.target.zoom, 0.0)
            }
            assertEquals(from.source.y, flight.at(1e-6).source.y, 1.0)
            assertEquals(to.target.y, flight.at(1 - 1e-6).target.y, 1.0)
        }
        assertTrue("A long way is flown zoomed out", MovesFlight(from, cameras(3000.0, 100.0), 800.0, 600.0).at(0.5).zoom < 0.8)
        assertEquals(1.0, MovesFlight(from, cameras(10.0, 4010.0), 800.0, 600.0).at(0.5).zoom, 1e-9)
    }

    @Test
    fun testEndsAreOffScreenOnlyWhenNoneOfThemShows() {
        fun edge(
            top: Double,
            bottom: Double,
        ) = MoveEnd.of(MoveSpan(top, bottom), 24.0, 600.0).edge
        assertEquals(MoveEdge.ABOVE, edge(-100.0, 20.0))
        assertNull(edge(-100.0, 60.0))
        assertNull(edge(590.0, 900.0))
        assertEquals(MoveEdge.BELOW, edge(600.0, 900.0))
    }

    @Test
    fun testChipsStackWithoutOverlapAndCollapseTheFarthest() {
        fun request(
            block: Int,
            side: MoveSide,
            edge: MoveEdge,
            distance: Double,
            otherY: Double,
            pinned: Boolean = false,
        ) = ChipRequest(block, side, edge, distance, otherY, pinned)
        val requests =
            listOf(
                request(0, MoveSide.TARGET, MoveEdge.BELOW, 10.0, 50.0),
                request(1, MoveSide.TARGET, MoveEdge.BELOW, 900.0, 10.0, pinned = true),
                request(2, MoveSide.TARGET, MoveEdge.BELOW, 30.0, 70.0),
                request(3, MoveSide.TARGET, MoveEdge.BELOW, 20.0, 90.0),
                request(4, MoveSide.SOURCE, MoveEdge.BELOW, 5.0, 5.0),
                request(5, MoveSide.SOURCE, MoveEdge.ABOVE, 5.0, 5.0),
            )
        val chips = MovesChips.stack(requests, limit = 3)
        val target = chips.filter { it.side == MoveSide.TARGET }
        // From the edge up: the rest, then ends lower on the other side first, so ribbons don't cross.
        assertEquals(listOf(listOf(2, 3), listOf(0), listOf(1)), target.sortedBy { it.row }.map { it.blocks })
        assertTrue(target.first { it.blocks.size == 2 }.collapsed)
        for (edge in MoveEdge.entries) {
            val rows = chips.filter { it.edge == edge }.map { it.row }
            assertEquals("One chip per row unless both fit", rows.distinct(), rows)
        }
        val packed = MovesChips.stack(requests, limit = 3) { _, _ -> true }
        assertEquals(3, packed.filter { it.edge == MoveEdge.BELOW }.maxOf { it.row } + 1)
        assertEquals(0, packed.single { it.blocks == listOf(4) }.row)
    }

    @Test
    fun testRibbonsAreHitAlongTheirCurve() {
        val steep = MovesRibbon(0, MoveSpan(0.0, 20.0), MoveSpan(400.0, 420.0), clamped = false)
        assertEquals(MoveSpan(0.0, 20.0).top, steep.at(0.0, 100.0).top, 0.1)
        assertEquals(200.0, steep.at(50.0, 100.0).top, 0.1)
        assertEquals(400.0, steep.at(100.0, 100.0).top, 0.1)
        val path = steep.path(100.0)
        for (x in listOf(10.0, 33.0, 62.0, 95.0)) {
            val span = steep.at(x, 100.0)
            assertTrue("The hit area follows the painted band at $x", path.contains(x, span.top + 1) && !path.contains(x, span.top - 1))
            assertTrue(path.contains(x, span.bottom - 1) && !path.contains(x, span.bottom + 1))
        }
        val flat = MovesRibbon(1, MoveSpan(0.0, 400.0), MoveSpan(0.0, 400.0), clamped = false)
        assertEquals("The thinner ribbon wins", 0, MovesRibbon.hit(listOf(flat, steep), 50.0, 210.0, 100.0, 2.0)?.block)
        assertEquals(1, MovesRibbon.hit(listOf(flat, steep), 50.0, 300.0, 100.0, 2.0)?.block)
        assertNull(MovesRibbon.hit(listOf(steep), 50.0, 300.0, 100.0, 2.0))
    }

    @Test
    fun testNeighborsOnEitherSideDifferInColor() {
        val source = (0 until 200).toList()
        // Every seventh move follows its predecessor in the target, where a plain cycle of colors would repeat.
        val target = source.sortedWith(compareBy({ it % 8 }, { it }))
        val colors = MovesColors.assign(source, target, 8)
        for (order in listOf(source, target)) {
            order.zipWithNext { a, b -> assertNotEquals("$a and $b", colors[a], colors[b]) }
        }
        assertEquals(colors, MovesColors.assign(source, target, 8))
    }

    @Test
    fun testRowsSplitIntoMatchedAndContext() {
        val rows = MoveRows.of(4..9, setOf(4, 5, 8)) { line -> (line + 10).takeIf { line != 9 } }
        assertEquals(listOf(14..15, 18..18), rows.matched)
        assertEquals(listOf(16..17), rows.context)
        assertEquals(14, rows.first)
        assertEquals(18, rows.last)
        assertNull(MoveRows.of(1..3, setOf(1)) { null }.first)
    }

    @Test
    fun testHeadersStickWhileTheirSectionIsScrolledThrough() {
        fun header(
            y: Double,
            height: Double = 500.0,
            x: Double = 12.0,
        ) = stickyHeader(Rectangle2D.Double(x, y, 900.0, height), 600.0, 400.0, 24.0)
        assertEquals(100.0, header(100.0)!!.y, 0.0)
        assertEquals(0.0, header(-200.0)!!.y, 0.0)
        assertEquals("Pushed out by the next section", -14.0, header(-490.0)!!.y, 0.0)
        assertNull(header(-600.0))
        assertNull(header(401.0))
        assertEquals("In view when scrolled sideways", 0.0, header(0.0, x = -300.0)!!.x, 0.0)
        assertEquals(10.0, header(0.0, height = 10.0)!!.height, 0.0)
    }
}

package dev.insight.review.wall

import org.junit.Assert.assertEquals
import org.junit.Test

class WallScrollTargetsTest {
    private val metrics = WallMetrics(charWidth = 8, lineHeight = 10, headerHeight = 20, padding = 5, gap = 24)

    private fun file(
        path: String,
        top: Int,
        vararg hunks: Int,
        canLoadMore: Boolean = false,
    ) = WallHunkFile(path, hunks.toList(), footerTop = top + 90, bottom = top + 100, canLoadMore)

    @Test
    fun aStepGoesToTheNearestHunkAcrossFiles() {
        val files = listOf(file("a", 0, 10, 50), file("b", 100, 110))
        assertEquals(WallHunkStep(110, null), wallHunkStep(files, 50, forward = true))
        assertEquals(WallHunkStep(50, null), wallHunkStep(files, 110, forward = false))
        assertEquals(WallHunkStep(null, null), wallHunkStep(files, 110, forward = true))
    }

    @Test
    fun cutLinesBeforeTheNextHunkAreLoadedFirst() {
        val files = listOf(file("a", 0, 10, canLoadMore = true), file("b", 100, 110, 150, canLoadMore = true))
        assertEquals(WallHunkStep(110, "a"), wallHunkStep(files, 10, forward = true))
        assertEquals("A hunk before the footer is nearer", WallHunkStep(150, null), wallHunkStep(files, 110, forward = true))
        assertEquals("The last hunk may be among the cut lines", WallHunkStep(null, "b"), wallHunkStep(files, 150, forward = true))
        assertEquals(WallHunkStep(10, "a"), wallHunkStep(files, 110, forward = false))
        assertEquals(WallHunkStep(110, null), wallHunkStep(files, 150, forward = false))
    }

    @Test
    fun aRevealedRowIsCentredInACompactBodyWithinItsScroll() {
        fun scroll(
            row: Int,
            pinned: Int = 0,
        ) = wallRevealBodyScroll(row, metrics, cap = 130, contentHeight = 1_030, summary = 40, pinned)
        assertEquals(0, scroll(0))
        // The row is 540 down the body, of which 100 show.
        assertEquals(495, scroll(50))
        // A pinned summary takes 40 of the room and none of the scroll.
        assertEquals(475, scroll(50, pinned = 40))
        assertEquals(900, scroll(99))
    }

    @Test
    fun aRevealedRowOfAWholeCardIsCentredButNotAboveTheCard() {
        fun y(row: Int) =
            wallRevealCardY(
                row,
                metrics,
                WallRect(0, 100, 300, 2_000),
                summary = 0,
                zoom = 2.0,
                wallTop = 30,
                viewportHeight = 400,
                gap = 24,
            )
        assertEquals("The card's top less the gap", 206, y(0))
        assertEquals(30 + (100 + 25 + 1_000 + 5) * 2 - 200, y(100))
    }

    @Test
    fun aRevealedSkimRowClearsTheStickyHeader() {
        assertEquals(900, wallRevealSkimY(1_000, fileTop = 0, sticky = 20, viewportHeight = 300, gap = 24))
        assertEquals(776, wallRevealSkimY(1_000, fileTop = 0, sticky = 200, viewportHeight = 300, gap = 24))
        assertEquals(950, wallRevealSkimY(1_000, fileTop = 950, sticky = 20, viewportHeight = 300, gap = 24))
    }

    @Test
    fun coloursStartWithTheActiveCardThenThoseInView() {
        val cards =
            mapOf(
                "far" to WallRect(0, 900, 100, 50),
                "active" to WallRect(0, 5_000, 100, 50),
                "touching" to WallRect(0, 200, 100, 10),
                "edge" to WallRect(0, 150, 100, 500),
                "centre" to WallRect(0, 80, 100, 50),
            )
        val paths = cards.keys.toList()

        fun order(viewport: WallRect?) = wallHighlightOrder(paths, viewport, { it == "active" }, cards::getValue)
        // "touching" only meets the viewport's edge, so the larger card whose centre is farther comes before it.
        assertEquals(listOf("active", "centre", "edge", "touching", "far"), order(WallRect(0, 0, 200, 200)))
        assertEquals(paths, order(null))
    }
}

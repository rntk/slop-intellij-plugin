package dev.insight.review.wall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import java.awt.Point

class WallCameraTest {
    /** A 200×100 viewport onto a wall of 1000×1000 at 100%, which starts 20 below the page's top. */
    private class FakePage : WallCameraPage {
        var zoom: () -> Double = { 1.0 }
        var position = Point()
        var inViewport = true
        var relayouts = 0
        private var measured = 1.0
        override var isShowing = true

        override fun viewport(): WallViewport? {
            if (!inViewport) return null
            val side = (1000 * measured).toInt()
            return WallViewport(Point(position), Dimension(200, 100), Dimension(side, side + 20), Point(0, 20))
        }

        override fun moveTo(position: Point) {
            this.position = position
        }

        override fun relayout() {
            relayouts++
            measured = zoom()
        }

        override fun repaint() = Unit
    }

    private class FakeTimers : WallTimers {
        class Started(
            val delayMs: Int,
            val repeats: Boolean,
            val tick: () -> Unit,
        ) {
            var stopped = false
        }

        val started = mutableListOf<Started>()

        override fun start(
            delayMs: Int,
            repeats: Boolean,
            tick: () -> Unit,
        ): () -> Unit {
            val timer = Started(delayMs, repeats, tick)
            started += timer
            return { timer.stopped = true }
        }
    }

    private val page = FakePage()
    private val timers = FakeTimers()
    private var now = 0L
    private var reducedMotion = false
    private val zooms = mutableListOf<Double>()
    private val camera: WallCamera = WallCamera(page, timers, { now }, { reducedMotion }, ::zoomed).also { page.zoom = { it.zoom } }

    private fun zoomed() {
        zooms += page.zoom()
    }

    private fun tickAt(ms: Long) {
        now = ms * 1_000_000
        timers.started.last().tick()
    }

    @Test
    fun zoomKeepsTheContentUnderTheAnchorInPlace() {
        camera.scrollTo(300, 420)
        camera.zoomTo(2.0, Point(50, 30))
        // The wall's point (350, 430) was under the anchor and still is.
        assertEquals(Point(650, 850), page.position)
        assertTrue(camera.zoomTouched)
        assertEquals(listOf(2.0), zooms)

        camera.zoomTo(1.0, Point(50, 30))
        assertEquals(Point(300, 420), page.position)
    }

    @Test
    fun zoomStaysWithinItsLimitsAndThePage() {
        camera.zoomTo(100.0)
        assertEquals(WALL_MAX_ZOOM, camera.zoom, 0.0)
        camera.zoomTo(0.0)
        assertEquals(WALL_MIN_ZOOM, camera.zoom, 0.0)
        assertEquals(Point(0, 0), page.position)
        camera.zoomTo(1.0)
        camera.scrollTo(5000, -5)
        assertEquals(Point(800, 0), page.position)
    }

    @Test
    fun zoomWithoutAViewportOnlyChangesTheZoom() {
        page.inViewport = false
        camera.zoomTo(1.5)
        assertEquals(1.5, camera.zoom, 0.0)
        assertEquals(Point(), page.position)
        assertNull(camera.logicalViewport())
    }

    @Test
    fun automaticZoomGivesWayToTheReaders() {
        val extent = WallRect(0, 0, 250, 100)
        camera.autoZoom(extent, Dimension(200, 100))
        assertEquals(0.8, camera.zoom, 1e-9)
        assertFalse(camera.zoomTouched)
        camera.zoomTo(2.0)
        camera.autoZoom(extent, Dimension(200, 100))
        assertEquals(2.0, camera.zoom, 0.0)
        camera.reset()
        assertEquals(1.0, camera.zoom, 0.0)
        assertFalse(camera.zoomTouched)
    }

    @Test
    fun easingEndsAtTheTargetAfterItsDurationAndThenSettles() {
        var settled = 0
        camera.easeTo(2.0, Point(400, 600))
        camera.whenSettled { settled++ }
        val timer = timers.started.single()
        assertEquals(15, timer.delayMs)
        assertTrue(timer.repeats)

        tickAt(90)
        // Half the time covers 7/8 of the way.
        assertEquals(1.875, camera.zoom, 1e-9)
        assertEquals(Point(350, 525), page.position)
        assertEquals(0, settled)
        assertFalse(timer.stopped)

        tickAt(180)
        assertEquals(2.0, camera.zoom, 0.0)
        assertEquals(Point(400, 600), page.position)
        assertEquals(1, settled)
        assertTrue(timer.stopped)

        camera.whenSettled { settled++ }
        assertEquals("Nothing moves, so it runs now", 2, settled)
    }

    @Test
    fun movingTheWallStopsTheAnimationAndDropsWhatWaitedForIt() {
        camera.easeScrollTo(400, 600)
        camera.whenSettled { error("The animation never ended") }
        assertFalse("Scrolling is no choice of zoom", camera.zoomTouched)
        camera.scrollBy(10, 5)
        assertTrue(timers.started.single().stopped)
        assertEquals(Point(10, 5), page.position)
    }

    @Test
    fun reducedMotionAndHiddenWallsMoveAtOnce() {
        reducedMotion = true
        camera.easeScrollTo(400, 600)
        tickAt(0)
        assertEquals(Point(400, 600), page.position)

        page.isShowing = false
        camera.easeScrollTo(0, 0)
        assertEquals(1, timers.started.size)
        assertEquals(Point(0, 0), page.position)
    }

    @Test
    fun leavingACardReturnsToTheFirstOverview() {
        assertFalse(camera.leaveFocus())
        camera.scrollTo(100, 200)
        camera.beginFocus()
        page.isShowing = false
        camera.easeTo(1.5, Point(300, 300))
        camera.beginFocus()
        assertTrue(camera.focusing)
        assertTrue(camera.leaveFocus())
        assertFalse(camera.focusing)
        assertEquals(1.0, camera.zoom, 0.0)
        assertEquals(Point(100, 200), page.position)
    }

    @Test
    fun aClickWaitsUnlessTheWallMovesFirst() {
        var clicks = 0
        camera.afterClick { clicks++ }
        assertFalse(timers.started.last().repeats)
        timers.started.last().tick()
        assertEquals(1, clicks)

        camera.afterClick { clicks++ }
        camera.stopAnimation()
        assertTrue(timers.started.last().stopped)
    }

    @Test
    fun logicalViewportFollowsZoomAndOffset() {
        camera.zoomTo(2.0)
        page.position = Point(100, 220)
        assertEquals(WallRect(50, 100, 100, 50), camera.logicalViewport())
    }

    @Test
    fun aCardIsFittedWholeOnlyWhenAsked() {
        val rect = WallRect(100, 100, 100, 80)
        val (wide, _) = camera.cardFocus(page.viewport()!!, rect, 200, 10, fitHeight = false)
        assertEquals(1.5, wide, 0.0)
        val (whole, position) = camera.cardFocus(page.viewport()!!, rect, 200, 10, fitHeight = true)
        assertEquals(1.0, whole, 0.0)
        assertEquals(Point(50, 110), position)
    }
}

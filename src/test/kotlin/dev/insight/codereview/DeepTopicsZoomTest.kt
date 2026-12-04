package dev.insight.codereview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepTopicsZoomTest {
    @Test
    fun returningSwapsTheSavedAndCurrentViewsSoBackTogglesInAndOut() {
        val views = DeepTopicsViewReturn()
        val overview = DeepTopicsViewPoint(1.0, 0, 100)
        val topic = DeepTopicsViewPoint(2.0, 40, 900)
        assertNull(views.swap(topic))
        views.capture(overview)
        assertTrue(views.hasReturnPoint)
        assertEquals(overview, views.swap(topic))
        assertEquals(topic, views.swap(overview))
        views.clear()
        assertFalse(views.hasReturnPoint)
    }

    @Test
    fun focusZoomFillsMostOfTheViewportWithinLimits() {
        // 100 px at 1.0 into an 800 px viewport fills 80% at 6.4, capped at the focus maximum.
        assertEquals(DeepTopicsZoom.FOCUS_MAX, DeepTopicsZoom.focusZoom(100, 1.0, 800), 1e-9)
        // 400 px at 2.0 is 200 px unscaled, so 640 px takes 3.2, capped; 1000 px unscaled takes 0.64.
        assertEquals(0.64, DeepTopicsZoom.focusZoom(1000, 1.0, 800), 1e-9)
        assertEquals(DeepTopicsZoom.MIN, DeepTopicsZoom.focusZoom(100_000, 1.0, 800), 1e-9)
        assertEquals(1.5, DeepTopicsZoom.focusZoom(0, 1.5, 800), 1e-9)
    }

    @Test
    fun focusScrollCentersWhatFitsAndShowsTheStartOfWhatDoesNot() {
        // Fits: centered.
        assertEquals(100 to 450, DeepTopicsZoom.focusScroll(200, 500, 400, 600, 400, 200, 2000, 3000))
        // Too tall and too wide: top-left first.
        assertEquals(200 to 500, DeepTopicsZoom.focusScroll(200, 500, 900, 1500, 400, 200, 2000, 3000))
        // Clamped to the content.
        assertEquals(0 to 0, DeepTopicsZoom.focusScroll(0, 0, 10, 10, 400, 200, 300, 100))
    }

    @Test
    fun anchoredScrollKeepsThePointUnderTheAnchor() {
        assertEquals(250 to 650,DeepTopicsZoom.anchoredScroll(100, 300, 50, 50, 1.0, 2.0))
        assertEquals(0 to 0, DeepTopicsZoom.anchoredScroll(0, 0, 100, 100, 2.0, 1.0))
    }

    @Test
    fun keysScrollByStepsAndPagesWithinTheContent() {
        fun key(k: DeepTopicsKey, x: Int = 50, y: Int = 500) = DeepTopicsZoom.keyScroll(k, x, y, 40, 400, 200, 1000, 2000)
        assertEquals(50 to 460, key(DeepTopicsKey.UP))
        assertEquals(50 to 540, key(DeepTopicsKey.DOWN))
        assertEquals(10 to 500, key(DeepTopicsKey.LEFT))
        assertEquals(0 to 500, key(DeepTopicsKey.LEFT, x = 10))
        assertEquals(50 to 680, key(DeepTopicsKey.PAGE_DOWN))
        assertEquals(0 to 0, key(DeepTopicsKey.HOME))
        assertEquals(50 to 1800, key(DeepTopicsKey.END))
    }

    @Test
    fun easingStartsAtZeroAndSettlesAtOne() {
        assertEquals(0.0, DeepTopicsZoom.ease(0.0), 1e-9)
        assertEquals(1.0, DeepTopicsZoom.ease(1.0), 1e-9)
        assertEquals(1.0, DeepTopicsZoom.ease(2.0), 1e-9)
        assertTrue(DeepTopicsZoom.ease(0.5) > 0.5)
    }
}

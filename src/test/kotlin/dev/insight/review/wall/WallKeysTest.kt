package dev.insight.review.wall

import com.intellij.util.ui.JBUI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import java.awt.Point
import javax.swing.KeyStroke

class WallKeysTest {
    private class FakeCommands : WallCommands {
        val calls = mutableListOf<String>()
        override var mode = WallMode.CARDS
        override var activePath: String? = null

        override fun hasSummary(path: String) = path == "summarized.kt"

        override fun canReview(path: String) = path == "reviewable.kt"

        override fun navigate(
            dx: Int,
            dy: Int,
            page: Boolean,
            edge: Boolean,
        ) {
            calls += "navigate $dx $dy" + (if (page) " page" else "") + if (edge) " edge" else ""
        }

        override fun fit() = call("fit")

        override fun switchMode(next: WallMode) = call("mode $next")

        override fun stepHunk(forward: Boolean) = call("hunk $forward")

        override fun toggleFoldAll() = call("fold all")

        override fun step(forward: Boolean) = call("step $forward")

        override fun escapeCards() = call("escape")

        override fun openActive() = call("open")

        override fun toggleActiveSummary() = call("summary")

        override fun toggleActiveCompact() = call("compact")

        override fun toggleActiveViewed() = call("viewed")

        private fun call(name: String) {
            calls += name
        }
    }

    private class FakePage : WallCameraPage {
        var viewport: WallViewport? = null
        override val isShowing = false

        override fun viewport() = viewport

        override fun moveTo(position: Point) = Unit

        override fun relayout() = Unit

        override fun repaint() = Unit
    }

    private val commands = FakeCommands()
    private val page = FakePage()
    private val camera = WallCamera(page) {}
    private val keys = WallKeys(page, camera, commands).all

    private fun enabled(): Set<String> = keys.filter { it.enabled() }.mapTo(mutableSetOf()) { it.name }

    private fun press(stroke: String): String {
        val key = keys.single { KeyStroke.getKeyStroke(stroke) in it.strokes }
        commands.calls.clear()
        key.run()
        return commands.calls.joinToString()
    }

    @Test
    fun everyStrokeRunsOneCommandAndEveryNameIsUnique() {
        val strokes = keys.flatMap { it.strokes }
        assertEquals(strokes.size, strokes.toSet().size)
        assertEquals(keys.size, keys.map { it.name }.toSet().size)
    }

    @Test
    fun keysFollowTheModeAndTheActiveCard() {
        val hunks = setOf("next-hunk", "previous-hunk", "fold-all")
        val active = setOf("open", "compact")
        val always = keys.map { it.name }.toSet() - hunks - active - setOf("summary", "viewed", "overview", "zoom-fit")
        assertEquals(always + "zoom-fit", enabled())

        commands.activePath = "plain.kt"
        assertEquals(always + active + "zoom-fit" + "overview", enabled())
        commands.activePath = "summarized.kt"
        assertTrue("summary" in enabled())
        assertFalse("viewed" in enabled())
        commands.activePath = "reviewable.kt"
        assertFalse("summary" in enabled())
        assertTrue("viewed" in enabled())

        commands.activePath = "plain.kt"
        commands.mode = WallMode.SKIM
        assertEquals(always + active + hunks, enabled())
    }

    @Test
    fun escapeStaysAvailableWhileACardIsFocusedWithoutAnActiveOne() {
        page.viewport = WallViewport(Point(), Dimension(200, 100), Dimension(500, 900), Point())
        camera.beginFocus()
        assertTrue("overview" in enabled())
    }

    @Test
    fun scrollingStepsByLinePageAndEdge() {
        val step = JBUI.scale(48)
        assertEquals("navigate 0 $step", press("DOWN"))
        assertEquals("navigate -$step 0", press("shift UP"))
        assertEquals("Without a viewport a page is a step", "navigate 0 $step page", press("SPACE"))
        assertEquals("navigate 0 0 edge", press("END"))

        page.viewport = WallViewport(Point(), Dimension(step * 5, step * 3), Dimension(500, 900), Point())
        assertEquals("navigate 0 ${step * 2} page", press("PAGE_DOWN"))
        assertEquals("navigate -${step * 4} 0 page", press("shift PAGE_UP"))
        assertEquals("navigate -900 -900 edge", press("ctrl HOME"))
    }

    @Test
    fun zoomKeysMoveTheCameraAndMSwitchesTheMode() {
        press("ctrl EQUALS")
        assertEquals(1.25, camera.zoom, 0.0)
        press("meta MINUS")
        assertEquals(1.0, camera.zoom, 1e-9)
        press("ctrl shift EQUALS")
        press("ctrl 0")
        assertEquals(1.0, camera.zoom, 0.0)
        assertEquals("fit", press("ctrl shift 0"))
        assertEquals("mode SKIM", press("M"))
        commands.mode = WallMode.SKIM
        assertEquals("mode CARDS", press("M"))
    }
}

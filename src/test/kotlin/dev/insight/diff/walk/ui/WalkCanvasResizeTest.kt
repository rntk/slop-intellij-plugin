package dev.insight.diff.walk.ui

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.diff.walk.RenameFixture
import dev.insight.diff.walk.WalkedFixture
import dev.insight.review.FileSummaries
import java.awt.DefaultKeyboardFocusManager
import java.awt.Font
import java.awt.KeyboardFocusManager
import java.awt.image.BufferedImage
import javax.swing.UIManager

/** Cards follow their text and fonts after they were placed, and the focus ring stays on the viewport. */
class WalkCanvasResizeTest : BasePlatformTestCase() {
    private val files = RenameFixture.files
    private val step =
        WalkedFixture.finished.steps
            .first()

    private fun walkthrough(explanation: String) = WalkedFixture.finished.copy(steps = listOf(step.copy(explanation = explanation)))

    private fun noteHeight(
        canvas: WalkCanvas,
        lines: Int,
    ): Int {
        val uiFont = UIUtil.getLabelFont()
        val ui = canvas.getFontMetrics(uiFont).height
        val small = canvas.getFontMetrics(uiFont.deriveFont(uiFont.size2D * 0.9f)).height
        return JBUI.scale(8) * 2 + ui + JBUI.scale(4) + lines * ui + JBUI.scale(4) + small + JBUI.scale(10)
    }

    private fun WalkCanvas.note() = board.card(walkNoteId(step.id))!!.rect

    private fun WalkCanvas.root() = board.card(step.rootHunk)!!.rect

    fun testANoteIsResizedWhenItsExplanationChanges() {
        val canvas = WalkCanvas(null)
        try {
            canvas.show(walkthrough("One"), files)
            canvas.openStep(step.id)
            assertEquals(noteHeight(canvas, lines = 1), canvas.note().height)

            canvas.show(walkthrough("One\nTwo\nThree"), files)
            assertEquals(noteHeight(canvas, lines = 3), canvas.note().height)
            assertTrue("The grown note pushes its root down", canvas.root().y >= canvas.note().bottom)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testANoteIsResizedToItsResolvedText() {
        val canvas = WalkCanvas(project, highlight = false)
        try {
            // Plain text keeps the blank lines between paragraphs; the resolved text painted with links doesn't.
            canvas.show(walkthrough("[the caller](src/A.kt#L6)\n\nTwo\n\nThree"), files)
            canvas.openStep(step.id)
            PlatformTestUtil.waitWithEventsDispatching(
                "The note is measured by the text painted with its links",
                { canvas.note().height == noteHeight(canvas, lines = 3) },
                10,
            )
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testResolvingAFileSummaryResizesBothCardsShowingIt() {
        val canvas = WalkCanvas(project, highlight = false)
        try {
            val shared = listOf(WalkedFixture.DECL, WalkedFixture.TTL)
            canvas.show(WalkedFixture.finished, files)
            shared.forEach(canvas::openHunk)
            val summary = "[Updated caller](src/A.kt#L6)\n\nRenamed declaration\n\nCache change"
            canvas.updateSummaries(FileSummaries(texts = mapOf(RenameFixture.user.path to summary)))
            canvas.toggleAllSummaries()

            fun cardHeight(id: String) = requireNotNull(canvas.board.card(id)).rect.height
            val unresolvedHeights = shared.associateWith(::cardHeight)
            PlatformTestUtil.waitWithEventsDispatching(
                "Both cards use the resolved summary text",
                { unresolvedHeights.all { (id, height) -> cardHeight(id) < height } },
                10,
            )
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testCardsAreResizedWhenFontsChange() {
        val canvas = WalkCanvas(null)
        var previous: Any? = null
        var replaced = false
        try {
            canvas.show(walkthrough("One\nTwo\nThree"), files)
            canvas.openStep(step.id)
            val hunkHeight = canvas.root().height
            val font = UIUtil.getLabelFont()
            previous = UIManager.put("Label.font", Font(font.name, font.style, font.size * 2))
            replaced = true

            canvas.updateUI()

            assertEquals(noteHeight(canvas, lines = 3), canvas.note().height)
            assertTrue(canvas.root().height > hunkHeight)
            assertTrue(canvas.root().y >= canvas.note().bottom)
        } finally {
            if (replaced) UIManager.put("Label.font", previous)
            Disposer.dispose(canvas)
        }
    }

    fun testTheFocusRingFramesTheViewportAtAnyPanAndZoom() {
        val canvas = WalkCanvas(null)
        val previous = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        try {
            canvas.setSize(800, 600)
            canvas.show(walkthrough("One"), files)
            canvas.openStep(step.id)
            canvas.focus(null)
            canvas.zoomTo(0.5)
            val down = canvas.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).get(javax.swing.KeyStroke.getKeyStroke("PAGE_DOWN"))
            canvas.actionMap.get(down).actionPerformed(null)

            fun paint(): BufferedImage {
                val image = BufferedImage(canvas.width, canvas.height, BufferedImage.TYPE_INT_ARGB)
                val g = image.createGraphics()
                try {
                    canvas.paint(g)
                } finally {
                    g.dispose()
                }
                return image
            }
            val unfocused = paint()
            KeyboardFocusManager.setCurrentKeyboardFocusManager(
                object : DefaultKeyboardFocusManager() {
                    override fun getFocusOwner() = canvas
                },
            )
            val focused = paint()

            for ((x, y) in listOf(1 to 300, 799 to 300, 400 to 1, 400 to 599)) {
                assertTrue("No ring at $x, $y", unfocused.getRGB(x, y) != focused.getRGB(x, y))
            }
        } finally {
            KeyboardFocusManager.setCurrentKeyboardFocusManager(previous)
            Disposer.dispose(canvas)
        }
    }
}

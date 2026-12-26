package dev.insight.diff.walk.ui

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.diff.walk.RenameFixture
import dev.insight.diff.walk.WalkedFixture
import dev.insight.diff.walk.Walkthrough
import dev.insight.diff.walk.reviewFile
import dev.insight.diff.walk.walkHunks
import dev.insight.review.FileSummaries
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage

/**
 * Pins where a card's parts are painted against the size it is given, both in terms of the fonts' heights. The parts are found
 * by their tooltips, so the expected numbers are written out here rather than read from the canvas.
 */
class WalkCardGeometryTest : BasePlatformTestCase() {
    private val files = RenameFixture.files

    private lateinit var canvas: WalkCanvas

    override fun setUp() {
        super.setUp()
        canvas = WalkCanvas(null).apply { setSize(1600, 1200) }
    }

    override fun tearDown() {
        try {
            Disposer.dispose(canvas)
        } finally {
            super.tearDown()
        }
    }

    private val uiFont get() = UIUtil.getLabelFont()
    private val ui get() = canvas.getFontMetrics(uiFont).height
    private val small get() = canvas.getFontMetrics(uiFont.deriveFont(uiFont.size2D * 0.9f)).height
    private val code
        get() =
            EditorColorsManager.getInstance().globalScheme.let {
                canvas.getFontMetrics(it.getFont(EditorFontType.PLAIN).deriveFont(it.editorFontSize2D)).height
            }
    private val pad get() = JBUI.scale(8)
    private val title get() = ui + JBUI.scale(4)
    private val place get() = small + JBUI.scale(4)
    private val chips get() = small + JBUI.scale(10)

    /** The rows of card [cardId], from its top, where hovering somewhere across it gives a tooltip [matching]; null when none does. */
    private fun band(
        cardId: String,
        matching: (String) -> Boolean,
    ): IntRange? {
        canvas.reveal(cardId, glide = false)
        val image = BufferedImage(canvas.width, canvas.height, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        try {
            canvas.paint(g)
        } finally {
            g.dispose()
        }
        val rect = canvas.board.card(cardId)!!.rect
        val left = (rect.x - canvas.cameraX).toInt()
        val top = (rect.y - canvas.cameraY).toInt()
        val rows =
            (0 until rect.height).filter { y ->
                (0 until rect.width step 4).any { x ->
                    val move = MouseEvent(canvas, MouseEvent.MOUSE_MOVED, 0, 0, left + x, top + y, 0, false)
                    canvas.getToolTipText(move)?.let(matching) == true
                }
            }
        if (rows.isEmpty()) return null
        assertEquals("The part is one band", rows.last() - rows.first() + 1, rows.size)
        return rows.first()..rows.last()
    }

    private fun height(cardId: String): Int =
        canvas.board
            .card(cardId)!!
            .rect.height

    private fun from(
        top: Int,
        height: Int,
    ): IntRange = top until top + height

    private fun assertHunkCard(
        cardId: String,
        rows: Int,
        above: Int,
        hidden: Boolean = false,
        chipTooltip: String? = "this card",
    ) {
        val rowsTop = pad + title + place + above
        val body = (rows + if (hidden) 1 else 0) * code
        assertEquals(rowsTop + body + JBUI.scale(6) + chips + pad, height(cardId))
        assertEquals(from(rowsTop, rows * code), band(cardId) { it == "Double-click to open the diff at this line" })
        val status = walkStatusTooltip(canvas.walkthrough.statusOf(cardId))
        assertEquals(from(pad + (title - small - JBUI.scale(4)) / 2, small + JBUI.scale(4)), band(cardId) { it == status })
        if (chipTooltip != null) {
            assertEquals(
                from(rowsTop + body + JBUI.scale(6), small + JBUI.scale(4)),
                band(cardId) { chipTooltip in it },
            )
        }
    }

    private fun captionBand(lines: Int) = 2 * JBUI.scale(5) + lines * ui + JBUI.scale(4)

    private fun summaryBand(lines: Int) = 2 * JBUI.scale(6) + lines * ui + JBUI.scale(4)

    fun testAHunkCardStacksItsTitleRowsAndChips() {
        canvas.show(WalkedFixture.finished, files)
        canvas.openHunk(WalkedFixture.DECL)
        assertHunkCard(WalkedFixture.DECL, rows = 4, above = 0)
    }

    fun testACaptionPushesTheRowsDown() {
        canvas.show(WalkedFixture.finished, files)
        canvas.openHunk(WalkedFixture.DECL)
        canvas.openAllLinked(WalkedFixture.DECL)
        assertHunkCard(WalkedFixture.A, rows = 4, above = captionBand(lines = 1))
    }

    fun testALongCaptionIsCutToThreeLines() {
        val links = WalkedFixture.finished.links.map { it.copy(reason = "a reason ".repeat(200)) }
        canvas.show(WalkedFixture.finished.copy(links = links), files)
        canvas.openHunk(WalkedFixture.DECL)
        canvas.openAllLinked(WalkedFixture.DECL)
        assertHunkCard(WalkedFixture.A, rows = 4, above = captionBand(lines = 3))
    }

    fun testASummaryPushesTheRowsDown() {
        canvas.show(WalkedFixture.finished, files)
        canvas.updateSummaries(FileSummaries(texts = mapOf("src/User.kt" to "One\nTwo\nThree"), pending = setOf("src/A.kt")))
        canvas.openHunk(WalkedFixture.DECL)
        canvas.openAllLinked(WalkedFixture.DECL)
        canvas.toggleAllSummaries()
        assertHunkCard(WalkedFixture.DECL, rows = 4, above = summaryBand(lines = 3))
        assertHunkCard(WalkedFixture.A, rows = 4, above = captionBand(lines = 1) + summaryBand(lines = 1))
        assertEquals("A file without a summary keeps its card", captionBand(lines = 1), height(WalkedFixture.B) - bareHeight(rows = 4))
    }

    private fun bareHeight(rows: Int) = pad + title + place + rows * code + JBUI.scale(6) + chips + pad

    fun testAnEmptySummaryTakesNoRoom() {
        canvas.show(WalkedFixture.finished, files)
        canvas.updateSummaries(FileSummaries(texts = mapOf("src/User.kt" to "")))
        canvas.openHunk(WalkedFixture.DECL)
        canvas.toggleAllSummaries()
        assertTrue(canvas.showsSummary(WalkedFixture.DECL))
        assertHunkCard(WalkedFixture.DECL, rows = 4, above = 0)
    }

    fun testHiddenRowsLeaveRoomForTheirCount() {
        val big = reviewFile("src/Big.kt", "@@ -1,1 +1,60 @@\n" + (1..60).joinToString("") { "+line $it\n" })
        val hunk = walkHunks(listOf(big)).single()
        canvas.show(Walkthrough.pending(listOf(hunk)), listOf(big))
        canvas.openHunk(hunk.id)
        assertHunkCard(hunk.id, rows = WALK_CARD_ROWS, above = 0, hidden = true, chipTooltip = null)
    }

    private fun showNote(explanation: String): String {
        val step =
            WalkedFixture.finished.steps
                .first()
                .copy(explanation = explanation)
        canvas.show(WalkedFixture.finished.copy(steps = listOf(step)), files)
        canvas.openStep(step.id)
        return walkNoteId(step.id)
    }

    private fun assertNote(
        explanation: String,
        lines: Int,
    ) {
        val note = showNote(explanation)
        val height = pad + title + lines * ui + JBUI.scale(4) + chips + pad
        assertEquals(height, height(note))
        assertEquals(
            from(height - pad - chips + JBUI.scale(4), small + JBUI.scale(4)),
            band(note) { it.startsWith("Open the step's next") },
        )
    }

    fun testANoteGrowsWithItsText() = assertNote("One\nTwo\nThree", lines = 3)

    fun testAnEmptyNoteKeepsOneLine() = assertNote("", lines = 1)

    fun testALongNoteIsCutToTwelveLines() = assertNote("Line\n".repeat(40), lines = 12)
}

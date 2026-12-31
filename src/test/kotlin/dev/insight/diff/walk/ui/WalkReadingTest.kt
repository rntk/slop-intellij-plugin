package dev.insight.diff.walk.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.diff.walk.RenameFixture
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.WalkViewedMarks
import dev.insight.diff.walk.WalkedFixture
import dev.insight.diff.walk.Walkthrough
import dev.insight.diff.walk.reviewFile
import dev.insight.diff.walk.walkHunks
import dev.insight.review.FileSummaries
import dev.insight.review.wall.WallMode
import dev.insight.settings.PreferenceKeys
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import javax.swing.JComponent
import javax.swing.KeyStroke

/** Reading the walkthrough: focusing a card, the skim column, viewed marks and the foldable steps. */
class WalkReadingTest : BasePlatformTestCase() {
    private val files = RenameFixture.files
    private val viewed = HashSet<String>()
    private lateinit var page: WalkthroughPage
    private val canvas get() = page.canvas

    override fun setUp() {
        super.setUp()
        forgetPreferences()
        page = newPage()
        show(WalkedFixture.finished)
    }

    override fun tearDown() {
        try {
            Disposer.dispose(page)
            forgetPreferences()
        } finally {
            super.tearDown()
        }
    }

    private fun forgetPreferences() {
        PropertiesComponent.getInstance().unsetValue(PreferenceKeys.wallMode(WALKTHROUGH_PREFERENCES_ID))
        PropertiesComponent.getInstance().unsetValue(PreferenceKeys.WALKTHROUGH_STEPS_HIDDEN)
    }

    private fun newPage(): WalkthroughPage {
        lateinit var created: WalkthroughPage

        fun mark(
            ids: List<String>,
            value: Boolean,
        ) {
            if (value) viewed += ids else viewed -= ids.toSet()
            created.syncViewed()
        }
        val marks =
            WalkViewedMarks(
                isViewed = { it.id in viewed },
                setHunks = ::mark,
                setFiles = { paths, value -> mark(WalkedFixture.hunks.filter { it.path in paths }.map(WalkHunk::id), value) },
            )
        created = WalkthroughPage(null, null, WalkthroughActions(viewed = marks))
        created.canvas.setSize(1000, 700)
        return created
    }

    private fun show(walk: Walkthrough) = page.show(WalkthroughContent(walk, files, built = true))

    private fun press(stroke: String) {
        val key = canvas.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(stroke))
        assertNotNull("Missing binding for $stroke", key)
        canvas.actionMap.get(key).actionPerformed(null)
    }

    private fun paint() {
        val image = BufferedImage(canvas.width, canvas.height, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        try {
            canvas.paint(g)
        } finally {
            g.dispose()
        }
    }

    private fun wheel(rotation: Int) =
        canvas.dispatchEvent(
            MouseWheelEvent(canvas, MouseEvent.MOUSE_WHEEL, 0, 0, 10, 10, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, rotation),
        )

    private fun groups() = page.steps.rows().filterIsInstance<WalkListRow.Group>()

    private fun hunkCards() = canvas.shownCards().filter { it.kind == WalkCard.Kind.HUNK }.map { it.id }

    private fun showLongHunk(): String {
        val long = "x".repeat(400)
        val big = reviewFile("src/Big.kt", "@@ -1,1 +1,60 @@\n" + (1..60).joinToString("") { "+line $it $long\n" })
        val hunk = walkHunks(listOf(big)).single()
        page.show(WalkthroughContent(Walkthrough.pending(listOf(hunk)), listOf(big)))
        canvas.openHunk(hunk.id)
        return hunk.id
    }

    fun testTabFocusesTheCurrentCardAndEscapeRestoresTheOverview() {
        canvas.openStep("S1")
        canvas.openAllLinked(WalkedFixture.DECL)
        canvas.fit()
        val overview = Triple(canvas.cameraX, canvas.cameraY, canvas.zoom)
        val current = canvas.board.focused
        press("TAB")
        assertTrue(canvas.focusing)
        assertEquals("The first Tab reads the current card", current, canvas.board.focused)
        assertTrue(canvas.zoom > overview.third)
        press("TAB")
        assertTrue(canvas.board.focused != current)
        press("ESCAPE")
        assertFalse(canvas.focusing)
        assertEquals(overview, Triple(canvas.cameraX, canvas.cameraY, canvas.zoom))
        assertNotNull(canvas.board.focused)
        press("ESCAPE")
        assertNull(canvas.board.focused)
    }

    fun testScrollKeysAndTheWheelMoveTheRowsOfAFocusedCard() {
        val id = showLongHunk()
        val y = canvas.cameraY
        press("PAGE_DOWN")
        assertTrue("Without focus the canvas scrolls", canvas.cameraY > y)
        assertEquals(0, canvas.firstRow(id))

        canvas.read(id)
        val at = canvas.cameraX to canvas.cameraY
        press("PAGE_DOWN")
        assertEquals(WALK_CARD_ROWS - 1, canvas.firstRow(id))
        wheel(1)
        assertEquals(WALK_CARD_ROWS + 2, canvas.firstRow(id))
        press("END")
        assertEquals(60 - WALK_CARD_ROWS, canvas.firstRow(id))
        press("RIGHT")
        press("HOME")
        assertEquals(0, canvas.firstRow(id))
        assertEquals("The canvas stays", at, canvas.cameraX to canvas.cameraY)
        paint()

        val capped =
            canvas.board
                .card(id)!!
                .rect.height
        press("typed c")
        assertTrue(
            canvas.board
                .card(id)!!
                .rect.height > capped,
        )
        press("typed c")
        assertEquals(
            capped,
            canvas.board
                .card(id)!!
                .rect.height,
        )
    }

    fun testSkimShowsEveryChangeOnceInStepOrderAndKeepsTheOpenedCards() {
        canvas.openStep("S1")
        val opened = canvas.board.cards
        press("typed m")
        assertEquals(WallMode.SKIM, canvas.mode)
        assertEquals("Cards", page.modeLink.text)
        assertEquals(WalkedFixture.hunks.size, hunkCards().size)
        assertEquals(
            WalkedFixture.finished.steps
                .first()
                .hunks,
            hunkCards().take(4),
        )
        assertEquals("The current change stays current", WalkedFixture.DECL, canvas.board.focused)
        val rects = canvas.board.cards.map { it.rect }
        assertTrue(rects.zipWithNext().all { (a, b) -> a.bottom <= b.y && a.x == b.x && a.width == b.width })
        paint()

        press("TAB")
        assertEquals(WalkedFixture.A, canvas.board.focused)
        press("END")
        assertTrue(canvas.cameraY + canvas.height / canvas.zoom >= rects.last().bottom)
        press("HOME")
        assertEquals(
            canvas.board.cards
                .first()
                .id,
            canvas.board.focused,
        )

        val height =
            canvas.board
                .card(WalkedFixture.DECL)!!
                .rect.height
        canvas.focus(WalkedFixture.DECL)
        press("typed c")
        assertTrue(
            "Folded to its header",
            canvas.board
                .card(WalkedFixture.DECL)!!
                .rect.height < height,
        )
        paint()
        val width = rects.first().width
        canvas.zoomTo(0.5)
        assertTrue(
            "The column fills the view",
            canvas.board.cards
                .first()
                .rect.width > width,
        )

        press("typed m")
        assertEquals(opened, canvas.board.cards)
    }

    fun testSkimIsRemembered() {
        press("typed m")
        Disposer.dispose(page)
        page = newPage()
        show(WalkedFixture.finished)
        assertEquals(WallMode.SKIM, canvas.mode)
        assertEquals("Cards", page.modeLink.text)
        paint()
        page.openStep("S2")
        assertEquals(walkNoteId("S2"), canvas.board.focused)
        press("typed m")
        assertTrue(canvas.board.isEmpty)
    }

    fun testMarkingAChangeAFileAStepAndEverything() {
        canvas.openStep("S1")
        canvas.focus(WalkedFixture.DECL)
        press("typed v")
        assertEquals(setOf(WalkedFixture.DECL), viewed)
        assertEquals("1 / 7 viewed", page.viewedLabel.text)
        assertEquals(1, groups().first().viewed)
        press("typed V")
        assertEquals(setOf(WalkedFixture.DECL, WalkedFixture.TTL), viewed)
        press("typed V")
        assertTrue(viewed.isEmpty())
        canvas.toggleViewed(walkNoteId("S1"))
        assertEquals(
            WalkedFixture.finished
                .step("S1")!!
                .hunks
                .toSet(),
            viewed,
        )
        assertTrue(groups().first().allViewed)

        val click = MouseEvent(page.markAllLink, MouseEvent.MOUSE_CLICKED, 0, 0, 1, 1, 1, false, MouseEvent.BUTTON1)
        page.markAllLink.dispatchEvent(click)
        assertEquals(WalkedFixture.hunks.size, viewed.size)
        assertEquals("Mark all unviewed", page.markAllLink.text)

        page.steps.list.selectedIndex = 0
        page.steps.list.actionMap
            .get("walkthrough-list-viewed-false")
            .actionPerformed(null)
        assertEquals("A step row marks its step", 3, viewed.size)
    }

    fun testOnlyUnviewedHidesViewedChangesEverywhereAndMovesOn() {
        canvas.openStep("S1")
        canvas.openAllLinked(WalkedFixture.DECL)
        page.viewedFilter.selectedItem = WalkViewedFilter.UNVIEWED
        canvas.read(WalkedFixture.DECL)
        press("typed v")
        assertFalse(WalkedFixture.DECL in hunkCards())
        assertTrue(canvas.board.focused in hunkCards())
        assertTrue("The next change is read in its place", canvas.focusing)
        assertEquals(3, groups().first().shown)
        paint()

        canvas.toggleViewed(walkNoteId("S1"))
        assertFalse("A step with nothing to show goes with its note", groups().any { it.id == "S1" })
        assertTrue(canvas.shownCards().isEmpty())
        paint()

        page.viewedFilter.selectedItem = WalkViewedFilter.VIEWED
        assertEquals(4, hunkCards().size)
        page.viewedFilter.selectedItem = WalkViewedFilter.UNVIEWED
        canvas.openHunk(WalkedFixture.A)
        assertEquals("Following a link to a hidden change shows all again", WalkViewedFilter.ALL, page.viewedFilter.selectedItem)
        assertEquals(WalkedFixture.A, canvas.board.focused)
    }

    fun testTheFilterNarrowsTheSkimColumn() {
        viewed += listOf(WalkedFixture.DECL, WalkedFixture.TTL)
        page.syncViewed()
        press("typed m")
        press("typed n")
        assertEquals("N goes to the next unviewed change", WalkedFixture.A, canvas.board.focused)
        page.viewedFilter.selectedItem = WalkViewedFilter.UNVIEWED
        assertEquals(WalkedFixture.hunks.size - 2, hunkCards().size)
        assertFalse(walkNoteId("S2") in canvas.board)
        press("typed v")
        assertEquals("The next change takes its place", WalkedFixture.B, canvas.board.focused)
        paint()
    }

    fun testStepsFoldAwayAndStayFolded() {
        assertTrue(page.stepsPanel.isVisible)
        press("typed l")
        assertFalse(page.stepsPanel.isVisible)
        assertEquals("Show steps", page.stepsLink.text)
        Disposer.dispose(page)
        page = newPage()
        assertFalse(page.stepsPanel.isVisible)
        page.toggleSteps()
        assertTrue(page.stepsPanel.isVisible)
    }

    fun testSummariesFollowCardsOpenedLaterAndShowOncePerFileInSkim() {
        val summaries = FileSummaries(texts = mapOf("src/User.kt" to "Declares it.", "src/A.kt" to "Calls it."))
        page.show(WalkthroughContent(WalkedFixture.finished, files, built = true, summaries = summaries))
        canvas.openStep("S1")
        canvas.toggleAllSummaries()
        canvas.openHunk(WalkedFixture.A)
        assertTrue("A card opened later shows its summary too", canvas.showsSummary(WalkedFixture.A))
        canvas.toggleAllSummaries()
        press("typed m")
        canvas.toggleAllSummaries()
        assertTrue(canvas.showsSummary(WalkedFixture.DECL))
        assertFalse("The file's summary is above its first change only", canvas.showsSummary(WalkedFixture.TTL))
        paint()
    }

    fun testKeysTheIdeAlsoBindsAreComponentShortcuts() {
        val bound =
            com.intellij.openapi.actionSystem.ex.ActionUtil
                .getActions(canvas)
                .flatMap { it.shortcutSet.shortcuts.toList() }
                .filterIsInstance<com.intellij.openapi.actionSystem.KeyboardShortcut>()
                .mapTo(HashSet()) { it.firstKeyStroke }
        for (stroke in listOf("TAB", "shift TAB", "ESCAPE", "PAGE_UP", "PAGE_DOWN", "HOME", "END", "UP", "DOWN", "ENTER", "SPACE")) {
            assertTrue(stroke, KeyStroke.getKeyStroke(stroke) in bound)
        }
    }
}

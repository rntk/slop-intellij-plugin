package dev.insight.review.wall

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import dev.insight.diff.DIFFS_WALL_LABELS
import dev.insight.diff.DiffsWallContent
import dev.insight.diff.DiffsWallView
import dev.insight.diff.wallBlock
import dev.insight.model.ReviewFile
import dev.insight.review.FileSummaries
import dev.insight.review.WallBlock
import dev.insight.review.WallLine
import dev.insight.review.WallScope
import dev.insight.review.ui.AtomRowTransitions
import dev.insight.testing.descendants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Point
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JScrollPane
import javax.swing.JViewport

/** Exercises the wall's bindings, mouse handlers and viewport without a project fixture. */
class WallNavigationSwingTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    @get:Rule
    val runOnEdt =
        TestRule { test, _ ->
            object : Statement() {
                override fun evaluate() =
                    runInEdtAndWait {
                        try {
                            resetSavedWallModes()
                            test.evaluate()
                        } finally {
                            resetSavedWallModes()
                        }
                    }
            }
        }

    private fun wall(
        openLine: (String, WallLine?) -> Unit = { _, _ -> },
        onContext: ((WallBlock, WallLine?, RelativePoint) -> Unit)? = null,
        loadChunk: Int = WALL_LOAD_CHUNK,
    ) = WallView(
        DIFFS_WALL_LABELS,
        openLine,
        {},
        onContext = onContext,
        loadChunk = loadChunk,
    )

    @Test
    fun testFocusedNavigationScrollsTheBodyAndKeepsTheCanvasStillAtTheEdges() =
        withWall { wall, pane, surface ->
            val first = wall.blocks.first()
            assertTrue(first.active && first.isCompact)
            pressKey(surface, "DOWN")
            assertEquals("An active overview card does not take navigation", Point(), first.bodyScroll)
            pressKey(surface, "ctrl EQUALS")
            pressKey(surface, "RIGHT")
            assertEquals("Zooming manually does not enter Tab focus mode", Point(), first.bodyScroll)
            pressKey(surface, "ctrl 0")
            pressKey(surface, "TAB")
            val canvas = pane.viewport.viewPosition

            fun stationary(stroke: String) {
                pressKey(surface, stroke)
                assertEquals("$stroke must keep the focused canvas still", canvas, pane.viewport.viewPosition)
            }
            stationary("DOWN")
            val line = first.bodyScroll.y
            assertTrue(line > 0)
            stationary("UP")
            assertEquals(0, first.bodyScroll.y)
            stationary("SPACE")
            val page = first.bodyScroll.y
            assertTrue(page > line)
            stationary("shift SPACE")
            assertEquals(0, first.bodyScroll.y)
            stationary("PAGE_DOWN")
            assertEquals(page, first.bodyScroll.y)
            stationary("PAGE_UP")
            assertEquals(0, first.bodyScroll.y)
            stationary("END")
            val bottom = first.bodyScroll.y
            assertTrue(bottom > page)
            stationary("DOWN")
            stationary("SPACE")
            stationary("END")
            assertEquals(bottom, first.bodyScroll.y)
            stationary("HOME")
            stationary("UP")
            stationary("PAGE_UP")
            assertEquals(0, first.bodyScroll.y)
            stationary("RIGHT")
            val horizontal = first.bodyScroll.x
            assertTrue(horizontal > 0)
            stationary("LEFT")
            assertEquals(0, first.bodyScroll.x)
            stationary("shift PAGE_DOWN")
            assertTrue(first.bodyScroll.x > horizontal)
            stationary("shift PAGE_UP")
            assertEquals(0, first.bodyScroll.x)
            stationary("ctrl END")
            val end = first.bodyScroll
            assertEquals(bottom, end.y)
            assertTrue(end.x > horizontal)
            stationary("RIGHT")
            assertEquals(end, first.bodyScroll)
            stationary("ctrl HOME")
            assertEquals(Point(), first.bodyScroll)

            pressKey(surface, "TAB")
            assertTrue(wall.blocks[1].active)
            pressKey(surface, "DOWN")
            assertTrue(wall.blocks[1].bodyScroll.y > 0)
            assertEquals("Navigation belongs to the new card", Point(), first.bodyScroll)
            pressKey(surface, "ESCAPE")
            assertTrue(wall.blocks[1].active)
            val before = wall.blocks[1].bodyScroll
            // Supply scrollable page space explicitly; this headless fixture has no window to validate it.
            pane.viewport.viewSize = java.awt.Dimension(pane.viewport.width + 200, pane.viewport.height + 200)
            pane.viewport.viewPosition = Point()
            pressKey(surface, "DOWN")
            assertEquals(before, wall.blocks[1].bodyScroll)
            assertTrue("Escape restores canvas scrolling", pane.viewport.viewPosition.y > 0)
        }

    @Test
    fun testHorizontalOnlyCardRoutesVerticalNavigationToCanvas() =
        withWall { wall, pane, surface ->
            val first = wall.blocks.first()
            pressKey(surface, "TAB")
            pressKey(surface, "C")
            assertFalse(first.isCompact)
            makeCanvasScrollable(pane)
            pressKey(surface, "DOWN")
            val afterKey = pane.viewport.viewPosition
            assertTrue(afterKey.y > 0)
            wheel(first)
            assertTrue(pane.viewport.viewPosition.y > afterKey.y)
            assertEquals(0, first.bodyScroll.y)

            val canvas = pane.viewport.viewPosition
            pressKey(surface, "RIGHT")
            val afterRight = first.bodyScroll.x
            assertTrue(afterRight > 0)
            wheel(surface, modifiers = InputEvent.SHIFT_DOWN_MASK)
            assertTrue(first.bodyScroll.x > afterRight)
            assertEquals(canvas, pane.viewport.viewPosition)

            pressKey(surface, "ctrl END")
            val end = first.bodyScroll
            val canvasEnd = pane.viewport.viewPosition
            assertTrue(canvasEnd.y > canvas.y)
            assertEquals(canvas.x, canvasEnd.x)
            wheel(first, modifiers = InputEvent.SHIFT_DOWN_MASK)
            pressKey(surface, "RIGHT")
            assertEquals(end, first.bodyScroll)
            assertEquals(canvasEnd, pane.viewport.viewPosition)
        }

    @Test
    fun testVerticalOnlyCardRoutesHorizontalNavigationToCanvas() =
        withWall(wideRows = false) { wall, pane, surface ->
            val first = wall.blocks.first()
            pressKey(surface, "TAB")
            makeCanvasScrollable(pane)
            pressKey(surface, "RIGHT")
            val afterKey = pane.viewport.viewPosition
            assertTrue(afterKey.x > 0)
            wheel(first, modifiers = InputEvent.SHIFT_DOWN_MASK)
            assertTrue(pane.viewport.viewPosition.x > afterKey.x)
            assertEquals(0, first.bodyScroll.x)

            val canvas = pane.viewport.viewPosition
            pressKey(surface, "END")
            val end = first.bodyScroll
            assertTrue(end.y > 0)
            wheel(first)
            pressKey(surface, "DOWN")
            assertEquals(end, first.bodyScroll)
            assertEquals(canvas, pane.viewport.viewPosition)
        }

    @Test
    fun testWheelFollowsTabFocusAndSecondEscapeClearsCurrentCard() =
        withWall { wall, pane, surface ->
            val (first, second) = wall.blocks
            pressKey(surface, "TAB")
            val canvas = pane.viewport.viewPosition
            wheel(second)
            assertTrue(first.bodyScroll.y > 0)
            wheel(surface, modifiers = InputEvent.SHIFT_DOWN_MASK)
            assertTrue(first.bodyScroll.x > 0)
            assertEquals(Point(), second.bodyScroll)
            pressKey(surface, "END")
            val bottom = first.bodyScroll
            wheel(first)
            assertEquals(bottom, first.bodyScroll)
            assertEquals(canvas, pane.viewport.viewPosition)

            pressKey(surface, "ESCAPE")
            assertTrue(first.active)
            pane.viewport.viewSize = Dimension(pane.viewport.width + 200, pane.viewport.height + 200)
            pane.verticalScrollBar.isVisible = true
            pane.viewport.viewPosition = Point()
            wheel(first)
            assertEquals(bottom, first.bodyScroll)
            assertTrue(pane.viewport.viewPosition.y > 0)

            pressKey(surface, "ESCAPE")
            assertFalse(wall.blocks.any { it.active })
            assertFalse(surface.actionMap.get("open").isEnabled)
            pane.viewport.viewPosition = Point()
            wheel(second)
            assertTrue(pane.viewport.viewPosition.y > 0)
            pressKey(surface, "HOME")
            assertEquals(Point(), pane.viewport.viewPosition)
            assertEquals(Point(), second.bodyScroll)
            assertEquals(bottom, first.bodyScroll)

            pressKey(surface, "TAB")
            assertTrue(first.active)
            wheel(second, rotation = -1)
            assertTrue(first.bodyScroll.y < bottom.y)
        }

    private fun makeCanvasScrollable(pane: JScrollPane) {
        pane.viewport.viewSize = Dimension(pane.viewport.width + 200, pane.viewport.height + 200)
        pane.verticalScrollBar.isVisible = true
        pane.horizontalScrollBar.isVisible = true
        pane.viewport.viewPosition = Point()
    }

    private fun wheel(
        target: JComponent,
        rotation: Int = 1,
        modifiers: Int = 0,
    ) {
        target.dispatchEvent(
            MouseWheelEvent(
                target,
                MouseEvent.MOUSE_WHEEL,
                0L,
                modifiers,
                10,
                10,
                0,
                false,
                MouseWheelEvent.WHEEL_UNIT_SCROLL,
                3,
                rotation,
            ),
        )
    }

    @Test
    fun testViewedFileCanBeRestoredDuringItsPauseAndSkimKeepsTheNextFileInPlace() {
        val viewed = mutableSetOf<String>()
        val wall =
            WallView(
                DIFFS_WALL_LABELS,
                { _, _ -> },
                {},
                chats = null,
                highlighter = null,
                openOnCanvas = null,
                onContext = null,
                summarize = null,
                cardWidthScale = 1.0,
                links = WallLinkSupport(),
                review = WallReviewSupport(viewed::contains, { path, value -> if (value) viewed.add(path) else viewed.remove(path) }),
            )
        try {
            var time = 0L
            wall.contentTime = { time }
            val files =
                ('a'..'d').map { name ->
                    WallBlock("$name.kt", "$name.kt", "", List(36) { WallLine(WallLine.Kind.ADDED, "+line $it") }, 0)
                }
            wall.show(WallContent(WallScope(null, "Changes"), files))
            wall.switchMode(WallMode.SKIM)
            val pane = JScrollPane(wall.card).apply { setSize(1000, 420) }
            layoutTree(pane)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            wall.animateContent = true
            wall.setShowOnlyUnviewed(true)
            val (first, second) = wall.blocks
            val expandedHeight = first.height
            viewed += first.block.path
            wall.syncReviewed()
            time += AtomRowTransitions.HOLD_MS - 1
            wall.advanceContentMotion()
            assertEquals(expandedHeight, first.height)
            viewed -= first.block.path
            wall.syncReviewed()
            time += AtomRowTransitions.HOLD_MS
            wall.advanceContentMotion()
            assertSame(first, wall.blocks.first())

            pane.viewport.viewPosition = Point(0, second.y)
            val secondOnScreen = second.y - pane.viewport.viewPosition.y
            viewed += first.block.path
            wall.syncReviewed()
            time += AtomRowTransitions.HOLD_MS
            wall.advanceContentMotion()
            time += AtomRowTransitions.COLLAPSE_MS / 2
            wall.advanceContentMotion()
            assertTrue(first.height in 1 until expandedHeight)
            assertEquals(secondOnScreen, second.y - pane.viewport.viewPosition.y)
            time += AtomRowTransitions.COLLAPSE_MS
            wall.advanceContentMotion()
            assertSame(second, wall.blocks.first())
            assertEquals(secondOnScreen, second.y - pane.viewport.viewPosition.y)
            viewed -= first.block.path
            wall.syncReviewed()
            time += AtomRowTransitions.EXPAND_MS
            wall.advanceContentMotion()
            assertEquals(files.map { it.path }, wall.blocks.map { it.block.path })
            assertEquals(secondOnScreen, second.y - pane.viewport.viewPosition.y)

            wall.switchMode(WallMode.CARDS)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            layoutTree(pane)
            val (firstCard, secondCard) = wall.blocks
            val firstSlot = firstCard.bounds
            val secondSlot = secondCard.bounds
            viewed += firstCard.block.path
            wall.setShowOnlyUnviewed(false)
            wall.setShowOnlyUnviewed(true)
            time += AtomRowTransitions.COLLAPSE_MS
            wall.advanceContentMotion()
            assertSame(secondCard, wall.blocks.first())
            assertEquals(secondSlot, secondCard.bounds)
            wall.setShowOnlyUnviewed(false)
            layoutTree(pane)
            time += AtomRowTransitions.EXPAND_MS
            wall.advanceContentMotion()
            assertEquals(firstSlot, wall.blocks.first().bounds)
            assertEquals(secondSlot, secondCard.bounds)
        } finally {
            Disposer.dispose(wall)
        }
    }

    @Test
    fun testSummaryBandCanReverseMidwayWithoutJumping() =
        withWall { wall, _, _ ->
            var time = 0L
            wall.contentTime = { time }
            wall.animateContent = true
            val view = wall.blocks.first()
            wall.toggleAllSummaries()
            assertTrue(view.showsSummary)
            assertEquals(0, view.summaryHeight)
            time += AtomRowTransitions.EXPAND_MS / 4
            wall.advanceContentMotion()
            val partlyOpen = view.summaryHeight
            assertTrue(partlyOpen > 0)
            wall.toggleAllSummaries()
            assertFalse(view.showsSummary)
            assertEquals(partlyOpen, view.summaryHeight)
            time += AtomRowTransitions.COLLAPSE_MS
            wall.advanceContentMotion()
            assertEquals(0, view.summaryHeight)
        }

    @Test
    fun testFocusedSummaryShowsAboveTheRowsAndNavigationKeepsScrollingThem() =
        withWall { wall, pane, surface ->
            val first = wall.blocks.first()
            pressKey(surface, "TAB")
            pressKey(surface, "DOWN")
            val diffScroll = first.bodyScroll
            val toggle = first.summaryToggle!!

            fun toggle() = leftPress(first, toggle.centerX.toInt(), toggle.centerY.toInt())
            toggle()
            assertTrue(first.showsSummary)
            assertTrue("The summary takes room above the rows", first.summaryHeight > 0)
            assertEquals("The summary joins the rows; the scroll stays", diffScroll, first.bodyScroll)
            val canvas = pane.viewport.viewPosition
            pressKey(surface, "SPACE")
            assertTrue(first.bodyScroll.y > diffScroll.y)
            pressKey(surface, "END")
            val end = first.bodyScroll
            pressKey(surface, "DOWN")
            assertEquals(end, first.bodyScroll)
            pressKey(surface, "HOME")
            assertEquals(Point(), first.bodyScroll)
            assertEquals(canvas, pane.viewport.viewPosition)
            toggle()
            assertFalse(first.showsSummary)
            assertEquals(0, first.summaryHeight)
        }

    @Test
    fun testClickFocusZoomsToTheSameViewAsTab() =
        withWall { wall, pane, surface ->
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            val (first, second) = wall.blocks
            val canvas = pane.viewport.viewPosition
            val cardSize = second.preferredSize
            clickCard(second)
            assertTrue(second.active)
            pressKey(surface, "DOWN")
            assertTrue(second.bodyScroll.y > 0)
            assertEquals(Point(), first.bodyScroll)
            PlatformTestUtil.waitWithEventsDispatching("Click should zoom to the card", { second.preferredSize.width > cardSize.width }, 5)
            val clickSize = second.preferredSize
            val clickPosition = pane.viewport.viewPosition

            pressKey(surface, "ESCAPE")
            assertTrue(second.active)
            assertEquals(cardSize, second.preferredSize)
            assertEquals(canvas, pane.viewport.viewPosition)
            pressKey(surface, "ESCAPE")
            assertFalse(wall.blocks.any { it.active })
            pressKey(surface, "shift TAB")
            assertTrue(second.active)
            assertEquals(clickSize, second.preferredSize)
            assertEquals(clickPosition, pane.viewport.viewPosition)
        }

    @Test
    fun testDoubleClickOpensTheRowBeforeClickZoom() {
        val opened = mutableListOf<Pair<String, WallLine?>>()
        withWall(openLine = { path, line -> opened += path to line }) { wall, pane, _ ->
            val card = wall.blocks[1]
            val size = card.preferredSize
            val position = pane.viewport.viewPosition
            val line = card.lineAt(60)
            assertNotNull(line)
            clickCard(card)
            clickCard(card, count = 2)
            assertEquals(listOf(card.block.path to line), opened)
            assertEquals(size, card.preferredSize)
            assertEquals(position, pane.viewport.viewPosition)
        }
    }

    private fun clickCard(
        target: JComponent,
        count: Int = 1,
    ) {
        for (id in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED)) {
            target.dispatchEvent(MouseEvent(target, id, 0L, 0, 20, 60, count, false, MouseEvent.BUTTON1))
        }
    }

    @Test
    fun testRightClickHandsTheBlockAndRowToTheHost() {
        val seen = mutableListOf<Triple<String, WallLine?, java.awt.Component?>>()
        withWall(onContext = { block, line, point -> seen += Triple(block.path, line, point.component) }) { wall, _, surface ->
            pressKey(surface, "ctrl 0")
            val block = wall.blocks[1]
            val m = block.metrics

            fun event(
                id: Int,
                y: Int,
                trigger: Boolean,
                button: Int = MouseEvent.BUTTON3,
            ) = MouseEvent(block, id, 0L, 0, 20, y, 1, trigger, button)
            val row5 = m.headerHeight + m.padding + 4 * m.lineHeight + m.lineHeight / 2
            block.dispatchEvent(event(MouseEvent.MOUSE_PRESSED, row5, true))
            assertEquals(listOf("b.kt"), seen.map { it.first })
            assertEquals(5, seen.single().second?.new)
            assertSame(block, seen.single().third)
            assertTrue("A right-click activates its block", block.active)
            // Windows reports the trigger on release.
            block.dispatchEvent(event(MouseEvent.MOUSE_RELEASED, row5, true))
            assertEquals(2, seen.size)
            // The header names no row.
            block.dispatchEvent(event(MouseEvent.MOUSE_PRESSED, 2, true))
            assertNull(seen.last().second)
            assertEquals(3, seen.size)
            // Left clicks and drags still belong to the block.
            block.dispatchEvent(event(MouseEvent.MOUSE_PRESSED, row5, false, MouseEvent.BUTTON1))
            block.dispatchEvent(event(MouseEvent.MOUSE_RELEASED, row5, false, MouseEvent.BUTTON1))
            block.dispatchEvent(event(MouseEvent.MOUSE_PRESSED, row5, false))
            assertEquals(3, seen.size)
            assertTrue(wall.blocks.first().let { !it.active })
        }
    }

    private fun withWall(
        onContext: ((WallBlock, WallLine?, RelativePoint) -> Unit)? = null,
        openLine: (String, WallLine?) -> Unit = { _, _ -> },
        wideRows: Boolean = true,
        test: (WallView, JScrollPane, JComponent) -> Unit,
    ) {
        val wall = wall(openLine, onContext)
        try {
            val suffix = if (wideRows) " " + "x".repeat(160) else ""
            val blocks =
                listOf("a.kt", "b.kt").map { path ->
                    WallBlock(path, path, "", (1..300).map { WallLine.source(it, "line $it$suffix") }, 0)
                }
            wall.show(
                WallContent(
                    WallScope(null, "All files"),
                    blocks,
                    FileSummaries(mapOf("a.kt" to (1..500).joinToString("\n") { "Summary line $it" })),
                ),
            )
            val pane = JScrollPane(wall.card)
            pane.setSize(1400, 900)
            layoutTree(pane)
            test(wall, pane, wall.blocks.first().parent as JComponent)
        } finally {
            Disposer.dispose(wall)
        }
    }

    @Test
    fun testPointerOnlyChecksSummaryAvailabilityInsideTheStickyHeader() {
        var summaryChecks = 0
        val wall =
            WallView(
                DIFFS_WALL_LABELS,
                { _, _ -> },
                {},
                null,
                null,
                null,
                null,
                { true },
                1.0,
                links =
                    WallLinkSupport(canSummarize = {
                        summaryChecks++
                        true
                    }),
            )
        try {
            val block = WallBlock("a.kt", "a.kt", "", (1..200).map { WallLine.source(it, "val row = $it") }, 0)
            wall.show(WallContent(WallScope(null, "All files"), listOf(block), FileSummaries(emptyMap())))
            val pane = JScrollPane(wall.card).apply { setSize(1400, 900) }
            layoutTree(pane)
            pressKey(wall.blocks.first().parent as JComponent, "M")
            layoutTree(pane)
            val view = wall.blocks.single()
            pane.viewport.viewPosition = Point(0, view.y + 300)
            layoutTree(pane)
            val toggle = view.summaryToggle!!
            assertTrue(toggle.y > 0)
            summaryChecks = 0

            fun movePointer(y: Int) {
                view.dispatchEvent(MouseEvent(view, MouseEvent.MOUSE_MOVED, 0L, 0, toggle.centerX.toInt(), y, 0, false))
            }

            movePointer(toggle.y - 1)
            movePointer(toggle.y + toggle.height)
            movePointer(toggle.y + toggle.height + 100)
            assertEquals(0, summaryChecks)
            assertEquals(Cursor.DEFAULT_CURSOR, view.cursor.type)

            movePointer(toggle.centerY.toInt())
            assertTrue(summaryChecks > 0)
            assertEquals(Cursor.HAND_CURSOR, view.cursor.type)
        } finally {
            Disposer.dispose(wall)
        }
    }

    @Test
    fun testSkimStacksWholeFullWidthBlocksWithStickyHeadersFoldsAndJumpsBetweenHunks() {
        val wall = wall()
        try {
            fun rows(prefix: String) =
                (1..3).flatMap { hunk ->
                    listOf(WallLine(WallLine.Kind.HUNK, "@@ -$hunk +$hunk @@")) +
                        (1..40).map { WallLine(WallLine.Kind.ADDED, "+$prefix $hunk.$it", new = it) }
                }
            val all = rows("a")
            val blocks =
                listOf(
                    WallBlock("a.kt", "a.kt", "", all.take(50), all.size - 50, all.drop(50)),
                    WallBlock("b.kt", "b.kt", "", rows("b"), 0),
                )
            wall.show(WallContent(WallScope(null, "All changes"), blocks, FileSummaries(mapOf("a.kt" to "Adds a."))))
            val pane = JScrollPane(wall.card)
            pane.setSize(1400, 900)
            layoutTree(pane)
            val surface = wall.blocks.first().parent as JComponent
            assertEquals(WallMode.CARDS, wall.mode)
            assertEquals(
                50,
                wall.blocks
                    .first()
                    .block.lines.size,
            )

            pressKey(surface, "M")
            layoutTree(pane)
            assertEquals(WallMode.SKIM, wall.mode)
            assertEquals(JViewport.SIMPLE_SCROLL_MODE, pane.viewport.scrollMode)
            val (a, b) = wall.blocks
            assertEquals("The skim column shows the rows the cards cut", all.size, a.block.lines.size)
            assertEquals(a.x, b.x)
            assertTrue("Blocks stack in one column", b.y > a.y + a.height)
            assertTrue("Blocks fill the page's width", a.width > 1200)
            assertFalse(a.isCompact)
            assertEquals(a.fullHeight, a.logical.height)

            // The header sticks to the viewport's top while its block scrolls under it.
            pane.viewport.viewPosition = Point(0, a.y + 300)
            layoutTree(pane)
            assertTrue(a.stickyTop > 0)
            assertEquals(0, b.stickyTop)

            // N moves to the next hunk header below the sticky header, across files.
            pane.viewport.viewPosition = Point(0, 0)
            val tops = mutableListOf<Int>()
            repeat(5) {
                pressKey(surface, "N")
                tops += pane.viewport.viewPosition.y
            }
            assertEquals(tops.sorted(), tops)
            assertEquals(5, tops.distinct().size)
            pressKey(surface, "shift N")
            assertEquals(tops[3], pane.viewport.viewPosition.y)

            pane.viewport.viewPosition = Point(0, 0)
            layoutTree(pane)
            pressKey(surface, "S")
            layoutTree(pane)
            assertTrue(
                "The summary shows above the rows, which keep their place below it",
                wall.blocks
                    .first()
                    .logical.height > a.fullHeight,
            )

            pressKey(surface, "C")
            layoutTree(pane)
            assertTrue(wall.blocks.first().isFolded)
            assertTrue(wall.blocks.first().height < 100)
            pressKey(surface, "shift C")
            assertTrue(wall.blocks.all { it.isFolded })
            pressKey(surface, "shift C")
            assertTrue(wall.blocks.none { it.isFolded })

            pressKey(surface, "M")
            layoutTree(pane)
            assertEquals(WallMode.CARDS, wall.mode)
            assertEquals(
                50,
                wall.blocks
                    .first()
                    .block.lines.size,
            )
            assertEquals(JViewport.BLIT_SCROLL_MODE, pane.viewport.scrollMode)
        } finally {
            Disposer.dispose(wall)
        }
    }

    @Test
    fun testUpdatingOneBlockKeepsUnchangedCardsAttached() {
        val wall = wall()
        try {
            val scope = WallScope(null, "All changes")
            val first = WallBlock("a.kt", "a.kt", "", listOf(WallLine.source(1, "val a = 1")), 0)
            val second = WallBlock("b.kt", "b.kt", "", listOf(WallLine.source(1, "val b = 1")), 0)
            wall.show(WallContent(scope, listOf(first, second)))
            val (firstView, secondView) = wall.blocks
            val surface = secondView.parent

            val edited = first.copy(lines = listOf(WallLine.source(1, "val a = 2")))
            wall.show(WallContent(scope, listOf(edited, second)))

            assertEquals(listOf(edited, second), wall.blocks.map { it.block })
            assertNotSame(firstView, wall.blocks.first())
            assertNull(firstView.parent)
            assertSame(secondView, wall.blocks.last())
            assertSame(surface, secondView.parent)
        } finally {
            Disposer.dispose(wall)
        }
    }

    @Test
    fun testChunkedLoadingShowsContinuationControlsPreservesPositionsAndWorksAcrossModes() {
        val wall = wall(loadChunk = 3)
        try {
            val allBlocks =
                (0 until 8).map { i ->
                    WallBlock("src/F$i.kt", "src/F$i.kt", "", listOf(WallLine.source(1, "fun f$i() = $i")), 0)
                }
            val byPath = allBlocks.associateBy { it.path }
            wall.show(
                WallContent(WallScope(null, "All changes"), emptyList(), allPaths = allBlocks.map { it.path }, blockFor = byPath::get),
            )
            val pane = JScrollPane(wall.card)
            pane.setSize(1400, 900)
            layoutTree(pane)

            val loadMoreLink = descendants(wall.card).filterIsInstance<ActionLink>().single { it.name == "diffs-wall-load-more" }

            fun moreCards() = descendants(wall.card).filterIsInstance<WallMoreView>()
            val headerLabel = descendants(wall.card).filterIsInstance<JLabel>().first { it.text.startsWith("Diffs wall") }

            assertEquals(listOf("src/F0.kt", "src/F1.kt", "src/F2.kt"), wall.blocks.map { it.block.path })
            assertEquals(8, wall.totalFilesCount)
            assertEquals(5, wall.remainingFilesCount)
            assertTrue(loadMoreLink.isVisible)
            assertEquals("Load next 3 (3 / 8)", loadMoreLink.text)
            assertEquals("Diffs wall · All changes · 8 files · 3 shown", headerLabel.text)
            assertEquals(1, moreCards().size)

            val initialPositions = wall.blocks.associate { it.block.path to it.location }
            loadMoreLink.doClick()
            layoutTree(pane)
            assertEquals((0 until 6).map { "src/F$it.kt" }, wall.blocks.map { it.block.path })
            assertEquals(2, wall.remainingFilesCount)
            assertEquals("Load all 2 (6 / 8)", loadMoreLink.text)
            initialPositions.forEach { (path, pos) ->
                assertEquals("Existing card $path keeps its position", pos, wall.blocks.single { it.block.path == path }.location)
            }

            // Switch to SKIM mode and load remaining chunk via the on-canvas continuation card.
            val surface = wall.blocks.first().parent as JComponent
            pressKey(surface, "M")
            layoutTree(pane)
            assertEquals(WallMode.SKIM, wall.mode)
            assertEquals(1, moreCards().size)
            val moreCard = moreCards().single()
            moreCard.dispatchEvent(
                MouseEvent(moreCard, MouseEvent.MOUSE_CLICKED, 0L, InputEvent.BUTTON1_DOWN_MASK, 10, 10, 1, false, MouseEvent.BUTTON1),
            )
            layoutTree(pane)

            assertEquals((0 until 8).map { "src/F$it.kt" }, wall.blocks.map { it.block.path })
            assertEquals(0, wall.remainingFilesCount)
            assertFalse(loadMoreLink.isVisible)
            assertTrue(moreCards().isEmpty())
            assertEquals("Diffs wall · All changes · 8 files", headerLabel.text)

            // Switching back to CARDS mode places the cards loaded while in SKIM mode cleanly.
            pressKey(surface, "M")
            layoutTree(pane)
            assertEquals(WallMode.CARDS, wall.mode)
            assertEquals(8, wall.blocks.size)
            val bounds = wall.blocks.map { it.bounds }
            for (i in bounds.indices) {
                for (j in i + 1 until bounds.size) {
                    assertFalse("Cards $i and $j must not overlap", bounds[i].intersects(bounds[j]))
                }
            }
        } finally {
            Disposer.dispose(wall)
        }
    }

    @Test
    fun testSkimModeLoadsRemainingLinesViaFooterAndNextHunkNavigation() {
        val patchA =
            buildString {
                append("@@ -1,1 +1,2100 @@\n")
                repeat(2100) { append("+line $it\n") }
                append("@@ -10,1 +2101,5 @@\n")
                repeat(5) { append("+tailA $it\n") }
            }
        val patchB =
            buildString {
                append("@@ -1,1 +1,2100 @@\n")
                repeat(2100) { append("+lineB $it\n") }
                append("@@ -10,1 +2101,5 @@\n")
                repeat(5) { append("+tailB $it\n") }
            }
        val blockA = wallBlock(ReviewFile("a.kt", "/a.kt", null, "modified", patchA, "fpA"))
        val blockB = wallBlock(ReviewFile("b.kt", "/b.kt", null, "modified", patchB, "fpB"))
        val totalA = 1 + 2100 + 1 + 5
        val totalB = 1 + 2100 + 1 + 5
        val wall = wall()
        try {
            wall.show(WallContent(WallScope(null, "All changes"), listOf(blockA, blockB)))
            val pane = JScrollPane(wall.card)
            pane.setSize(1400, 900)
            layoutTree(pane)
            val surface = wall.blocks.first().parent as JComponent

            pressKey(surface, "M")
            layoutTree(pane)
            assertEquals(WallMode.SKIM, wall.mode)

            val initialA = wall.blocks[0]
            assertEquals(WALL_MAX_SKIM_LINES, initialA.block.lines.size)
            assertEquals(totalA - WALL_MAX_SKIM_LINES, initialA.block.hiddenLines)
            assertTrue(initialA.canLoadMoreLines())
            assertTrue(
                initialA
                    .buildMenu()
                    .components
                    .filterIsInstance<JMenuItem>()
                    .any { it.text.startsWith("Load Remaining") },
            )

            // Clicking the footer row loads all remaining rows for a.kt.
            val footerY = initialA.rowTop(initialA.block.lines.size) + initialA.metrics.lineHeight / 2
            assertTrue(initialA.onMoreLines(Point(20, footerY)))
            leftPress(initialA, 20, footerY)
            layoutTree(pane)

            val expandedA = wall.blocks[0]
            assertEquals(totalA, expandedA.block.lines.size)
            assertEquals(0, expandedA.block.hiddenLines)
            assertFalse(expandedA.canLoadMoreLines())

            // Pressing N through a.kt reaches its later hunk past row 2,000, and pressing N on b.kt materializes its tail hunk too.
            pane.viewport.viewPosition = Point(0, 0)
            pressKey(surface, "N") // a.kt hunk 1
            pressKey(surface, "N") // a.kt hunk 2 (beyond row 2,000)
            val hunk2AY = pane.viewport.viewPosition.y
            assertTrue("Hunk 2 of a.kt should be reached below row 2,000", hunk2AY > expandedA.y + expandedA.rowTop(WALL_MAX_SKIM_LINES))

            pressKey(surface, "N") // b.kt hunk 1
            val hunk1BY = pane.viewport.viewPosition.y
            assertEquals(
                WALL_MAX_SKIM_LINES,
                wall.blocks[1]
                    .block.lines.size,
            )
            assertTrue(wall.blocks[1].canLoadMoreLines())

            pressKey(surface, "N") // loads b.kt remaining rows and lands on b.kt hunk 2
            val expandedB = wall.blocks[1]
            assertEquals(totalB, expandedB.block.lines.size)
            assertEquals(0, expandedB.block.hiddenLines)
            assertTrue(
                "Hunk 2 of b.kt should be reached after auto-loading remaining rows",
                pane.viewport.viewPosition.y > hunk1BY &&
                    pane.viewport.viewPosition.y > expandedB.y +
                    expandedB.rowTop(
                        WALL_MAX_SKIM_LINES,
                    ),
            )
            pressKey(surface, "shift N")
            assertEquals(hunk1BY, pane.viewport.viewPosition.y)
        } finally {
            Disposer.dispose(wall)
        }
    }

    @Test
    fun testManyOpenSummariesInSkimModeRankFromCachedLayoutBoundsOnScroll() {
        val count = WALL_ACTIVE_SUMMARY_LIMIT + 6
        val blocks =
            (0 until count).map { i ->
                val path = "src/File${i.toString().padStart(2, '0')}.kt"
                WallBlock(path, path, "", (1..8).map { WallLine.source(it, "fun f$i$it() = $it") }, 0)
            }
        val summaries = blocks.associate { it.path to "Summary paragraph for ${it.path} with enough detail to wrap." }
        val wall = wall()
        try {
            wall.show(WallContent(WallScope(null, "Many summaries"), blocks, FileSummaries(summaries)))
            val pane = JScrollPane(wall.card)
            pane.setSize(1400, 900)
            layoutTree(pane)
            val surface = wall.blocks.first().parent as JComponent

            pressKey(surface, "M")
            layoutTree(pane)
            assertEquals(WallMode.SKIM, wall.mode)

            wall.blocks.forEach(::clickSummaryToggle)
            layoutTree(pane)

            assertTrue(wall.blocks.all { it.showsSummary })
            wall.blocks.forEach { view ->
                val cached = wall.cachedLayoutRect(view.block.path)
                assertNotNull("Expected cached layout rect for ${view.block.path}", cached)
                assertEquals(WallRect(view.x, view.y, view.logical.width, view.logical.height), cached)
            }

            pane.viewport.viewPosition = Point(0, 0)
            layoutTree(pane)
            val activeAtTop = wall.activeSummaries
            assertEquals(WALL_ACTIVE_SUMMARY_LIMIT, activeAtTop.size)
            assertTrue(blocks.first().path in activeAtTop)

            val bottomY = (wall.blocks.last().y - 100).coerceAtLeast(0)
            pane.viewport.viewPosition = Point(0, bottomY)
            layoutTree(pane)
            val activeAtBottom = wall.activeSummaries
            assertEquals(WALL_ACTIVE_SUMMARY_LIMIT, activeAtBottom.size)
            assertTrue("Bottom summary should be active after scrolling to bottom", blocks.last().path in activeAtBottom)
            assertFalse("Top off-screen summary should hibernate after scrolling to bottom", blocks.first().path in activeAtBottom)
        } finally {
            Disposer.dispose(wall)
        }
    }

    @Test
    fun testLinkToUnloadedScopeFileLoadsOnlyThatCardWithoutMakingItRemovable() {
        val files =
            (0 until 5).map { i ->
                val path = "src/F$i.kt"
                ReviewFile(
                    path = path,
                    absolutePath = "/repo/$path",
                    previousPath = null,
                    status = "modified",
                    patch = "@@ -1,2 +1,2 @@\n fun f$i() = 1\n-fun target$i() = 0\n+fun target$i() = $i\n",
                    fingerprint = "fp$i",
                )
            }
        val wall = DiffsWallView({ _, _ -> }, {}, allFiles = { files }, loadChunk = 2)
        try {
            wall.show(DiffsWallContent(WallScope(null, "All changes"), files))
            val pane = JScrollPane(wall.card)
            pane.setSize(1400, 900)
            layoutTree(pane)
            assertEquals(listOf("src/F0.kt", "src/F1.kt"), wall.view.blocks.map { it.block.path })
            assertEquals(3, wall.view.remainingFilesCount)

            wall.view.textNavigator("src/F0.kt").openFile("src/F4.kt", files.last().absolutePath, 2..2, null)
            layoutTree(pane)

            assertEquals(listOf("src/F0.kt", "src/F1.kt", "src/F4.kt"), wall.view.blocks.map { it.block.path })
            assertEquals(2, wall.view.remainingFilesCount)
            val loaded = wall.view.blocks.single { it.block.path == "src/F4.kt" }
            assertTrue(loaded.active)
            assertEquals(setOf(3), loaded.highlightedRows())
            assertFalse(
                loaded
                    .buildMenu()
                    .components
                    .filterIsInstance<JMenuItem>()
                    .any { it.text == "Remove from Wall" },
            )
        } finally {
            Disposer.dispose(wall)
        }
    }

    @Test
    fun testCompactHeightMatchesVisibleAreaAndSeparatesBodyFromCanvasScroll() {
        val wall = wall()
        try {
            fun sourceBlock(
                path: String,
                lineCount: Int,
            ) = WallBlock(path, path, "", (1..lineCount).map { WallLine.source(it, "line $it") }, 0)
            val blocks =
                listOf(
                    sourceBlock("tall-ish.kt", 62),
                    sourceBlock("short.kt", 22),
                    sourceBlock("long.kt", 300),
                )
            wall.show(WallContent(WallScope(null, "All files"), blocks))
            val pane = JScrollPane(wall.card)
            pane.setSize(1400, 900)
            layoutTree(pane)
            val surface = wall.blocks.first().parent as JComponent
            val zoomLabel = descendants(pane).filterIsInstance<JLabel>().single { it.name == "diffs-wall-zoom" }
            val (tallIsh, shortCard, longCard) = wall.blocks
            val vpHeight = pane.viewport.height

            // A card slightly taller than the visible canvas area opens compact and stays within the viewport.
            assertTrue(tallIsh.contentHeight > vpHeight)
            assertTrue(tallIsh.isCompact)
            assertTrue(tallIsh.logical.height <= vpHeight)
            assertFalse(shortCard.isCompact)
            assertTrue(longCard.isCompact)
            assertEquals(tallIsh.capHeight, longCard.capHeight)

            // Focusing the compact card fits it inside the viewport and scrolls its body without moving the canvas.
            pressKey(surface, "TAB")
            assertTrue(tallIsh.active)
            assertTrue(tallIsh.height <= vpHeight)
            val tallFocusedZoom = zoomLabel.text
            val canvasFocused = pane.viewport.viewPosition
            pressKey(surface, "DOWN")
            assertTrue(tallIsh.bodyScroll.y > 0)
            assertEquals(canvasFocused, pane.viewport.viewPosition)

            // Switching Compact off expands the card to full height and routes scrolling to the canvas.
            pressKey(surface, "C")
            layoutTree(pane)
            assertFalse(tallIsh.isCompact)
            assertEquals(tallIsh.contentHeight, tallIsh.logical.height)
            assertTrue(tallIsh.height > vpHeight)
            val beforeCanvas = pane.viewport.viewPosition
            pressKey(surface, "DOWN")
            assertEquals(0, tallIsh.bodyScroll.y)
            assertTrue(pane.viewport.viewPosition.y > beforeCanvas.y)

            // Switching Compact back on caps it again and refits it inside the viewport.
            pressKey(surface, "C")
            layoutTree(pane)
            assertTrue(tallIsh.isCompact)
            assertTrue(tallIsh.height <= vpHeight)

            // Focusing a non-compact card keeps its rendered height within the viewport and matches compact cards' focus zoom.
            pressKey(surface, "TAB")
            assertTrue(shortCard.active)
            assertFalse(shortCard.isCompact)
            assertTrue(shortCard.height <= vpHeight)
            assertEquals(tallFocusedZoom, zoomLabel.text)

            // Tabbing to another compact card also preserves the exact same focus zoom.
            pressKey(surface, "TAB")
            assertTrue(longCard.active)
            assertTrue(longCard.isCompact)
            assertEquals(tallFocusedZoom, zoomLabel.text)

            // Escape back to overview and expand long.kt, then shrink the viewport: compact cards track the new height while expanded stays full.
            pressKey(surface, "ESCAPE")
            pressKey(surface, "C")
            layoutTree(pane)
            assertFalse(longCard.isCompact)
            pressKey(surface, "ESCAPE")

            pane.setSize(1400, 620)
            layoutTree(pane)
            val smallerVpHeight = pane.viewport.height
            assertTrue(tallIsh.isCompact)
            assertTrue(tallIsh.logical.height <= smallerVpHeight)
            assertTrue("Short card now exceeding the smaller viewport becomes compact", shortCard.isCompact)
            assertTrue(shortCard.logical.height <= smallerVpHeight)
            assertFalse("Explicitly expanded card stays full height on resize", longCard.isCompact)
            assertEquals(longCard.contentHeight, longCard.logical.height)
        } finally {
            Disposer.dispose(wall)
        }
    }

    @Test
    fun testScrolledSketchBarsReachCardRightEdge() {
        val wall = wall()
        try {
            val blockData =
                WallBlock(
                    "wide.kt",
                    "wide.kt",
                    "",
                    listOf(
                        WallLine.source(1, "short"),
                        WallLine.source(2, "x".repeat(500)),
                        WallLine.source(3, " ".repeat(150) + "y".repeat(400)),
                        WallLine(WallLine.Kind.CONTEXT, " " + "z".repeat(500)),
                        WallLine.source(5, "tail"),
                        WallLine.source(6, "end"),
                    ),
                    0,
                )
            wall.show(WallContent(WallScope(null, "All files"), listOf(blockData)))
            val pane = JScrollPane(wall.card).apply { setSize(1400, 900) }
            layoutTree(pane)
            val block = wall.blocks.single()
            val surface = block.parent as JComponent
            assertFalse("Short block must not show a vertical scroll thumb", block.isCompact)

            pressKey(surface, "TAB")
            repeat(20) {
                if (block.bodyScroll.x >= block.blockWidth / 2) return@repeat
                pressKey(surface, "shift PAGE_DOWN")
            }
            assertTrue(
                "Expected horizontal scroll >= half card width (scroll=${block.bodyScroll.x}, width=${block.blockWidth})",
                block.bodyScroll.x >= block.blockWidth / 2,
            )

            repeat(20) {
                if (block.isSketch()) return@repeat
                pressKey(surface, "ctrl MINUS")
            }
            layoutTree(pane)
            assertTrue("Block should be zoomed out to sketch mode", block.isSketch())
            assertTrue("Block width must stay wide enough to inspect right edge", block.width > 10)

            val image = BufferedImage(block.width, block.height, BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics()
            try {
                block.paint(g)
            } finally {
                g.dispose()
            }
            val bg = WallPaint.scheme().defaultBackground.rgb
            val sampleX = block.width - 3

            fun hasBarPixel(rowIndex: Int): Boolean {
                val yFrom = block.rowTop(rowIndex).coerceIn(0, image.height - 1)
                val yTo = block.rowTop(rowIndex + 1).coerceIn(yFrom + 1, image.height)
                return (yFrom until yTo).any { y -> image.getRGB(sampleX, y) != bg }
            }

            assertFalse("Short row scrolled off to the left must not paint at right edge", hasBarPixel(0))
            assertTrue("Long source row bar must reach card right edge when scrolled", hasBarPixel(1))
            assertTrue("Long indented source row bar must reach card right edge when scrolled", hasBarPixel(2))
            assertTrue("Long diff row bar must reach card right edge when scrolled", hasBarPixel(3))
        } finally {
            Disposer.dispose(wall)
        }
    }
}

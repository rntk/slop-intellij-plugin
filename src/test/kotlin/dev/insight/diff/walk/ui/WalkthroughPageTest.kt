package dev.insight.diff.walk.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.JBUI
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ToolCallEvent
import dev.insight.diff.DiffCanvasCards
import dev.insight.diff.DiffCanvasContent
import dev.insight.diff.DiffReviewState
import dev.insight.diff.ReviewSnapshot
import dev.insight.diff.showNotes
import dev.insight.diff.walk.HunkStatus
import dev.insight.diff.walk.LinkDirection
import dev.insight.diff.walk.RenameFixture
import dev.insight.diff.walk.WalkCanvasView
import dev.insight.diff.walk.WalkRelation
import dev.insight.diff.walk.WalkedFixture
import dev.insight.diff.walk.Walkthrough
import dev.insight.diff.walk.reviewFile
import dev.insight.diff.walk.scopedTo
import dev.insight.review.CanvasTabKey
import dev.insight.review.FileSummaries
import dev.insight.review.WallLine
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.wall.WALL_CANVAS_CHAT
import dev.insight.review.wall.WallChats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.awt.AWTKeyStroke
import java.awt.Container
import java.awt.Cursor
import java.awt.KeyboardFocusManager
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.KeyStroke

class WalkthroughPageTest : BasePlatformTestCase() {
    private val files = RenameFixture.files

    private fun layout(component: Container) {
        component.doLayout()
        component.components.forEach { if (it is Container) layout(it) }
    }

    private fun paint(canvas: WalkCanvas) {
        val image = BufferedImage(canvas.width, canvas.height, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        try {
            canvas.paint(g)
        } finally {
            g.dispose()
        }
    }

    /** Paints until hovering somewhere over card [cardId] names the `src/A.kt` line 6 link. */
    private fun awaitLinkTooltip(
        canvas: WalkCanvas,
        cardId: String,
        message: String,
    ) {
        val rect = canvas.board.card(cardId)!!.rect
        val left = ((rect.x - canvas.cameraX) * canvas.zoom).toInt()
        val top = ((rect.y - canvas.cameraY) * canvas.zoom).toInt()
        val xs = left until left + (rect.width * canvas.zoom).toInt() step 4
        val ys = top until top + (rect.height * canvas.zoom).toInt() step 4
        PlatformTestUtil.waitWithEventsDispatching(message, {
            paint(canvas)
            ys.any { y ->
                xs.any { x ->
                    val move = MouseEvent(canvas, MouseEvent.MOUSE_MOVED, 0, 0, x, y, 0, false)
                    canvas.getToolTipText(move)?.contains("src/A.kt:L6") == true
                }
            }
        }, 10)
    }

    fun testAScopedWalkthroughOpensOnItsPickAndTheSelectorSwitchesBack() {
        val selected = mutableListOf<String?>()
        val page = WalkthroughPage(null, null, WalkthroughActions(selectRun = { selected += it }))
        try {
            page.card.setSize(1400, 900)
            page.show(WalkthroughContent(WalkedFixture.finished, files, built = true, runs = listOf(WalkRunChoice.WHOLE_CHANGE)))
            assertFalse(page.runSelector.isVisible)
            page.activate(page.steps.rows().first())
            assertTrue(
                page.canvas.board.cards
                    .isNotEmpty(),
            )

            val scope =
                dev.insight.diff.walk
                    .WalkScope("Call in a", listOf(WalkedFixture.A))
            val scoped = WalkedFixture.finished.scopedTo(scope)
            val runs = listOf(WalkRunChoice.WHOLE_CHANGE, WalkRunChoice(scope.key, scope.label))
            page.show(WalkthroughContent(scoped, files, built = true, runs = runs))
            assertTrue(page.runSelector.isVisible)
            assertEquals(scope.key, (page.runSelector.selectedItem as WalkRunChoice).key)
            assertTrue("Filling the selector is not a choice", selected.isEmpty())
            val board = page.canvas.board
            assertTrue(WalkedFixture.A in board)
            assertTrue("The pick's linked changes open beside it", scoped.neighbors(WalkedFixture.A).all { it in board })
            assertEquals(WalkedFixture.A, board.focused)
            assertTrue(scoped.hunks.size < WalkedFixture.finished.hunks.size)

            page.runSelector.selectedItem = WalkRunChoice.WHOLE_CHANGE
            assertEquals(listOf<String?>(null), selected)
        } finally {
            Disposer.dispose(page)
        }
    }

    fun testThePageListsEveryHunkBeforeARunAndFollowsARunInPlace() {
        val runs = mutableListOf<String?>()
        val page = WalkthroughPage(null, null, WalkthroughActions(run = { runs += it }))
        try {
            page.card.setSize(1400, 900)
            page.show(WalkthroughContent(Walkthrough.pending(WalkedFixture.hunks), files))
            layout(page.card)
            assertEquals(1 + WalkedFixture.hunks.size, page.steps.rows().size)
            assertTrue(page.messageLabel.isVisible)
            assertTrue(page.messageLabel.text.contains("Not built yet"))
            val coverage = page.coverageBar
            assertEquals("Walkthrough coverage", coverage.accessibleContext.accessibleName)
            val pending = coverage.components.filterIsInstance<JButton>().single { it.isVisible }
            assertTrue(pending.isFocusable)
            assertTrue(pending.width > 0)
            assertTrue(pending.accessibleContext.accessibleAction.doAccessibleAction(0))
            assertEquals(WalkListFilter.of(HunkStatus.PENDING), page.steps.filter.selectedItem)
            page.steps.filter.selectedItem = WalkListFilter.ALL

            page.show(WalkthroughContent(WalkedFixture.running, files, running = true, progress = "Walking · 5 / 7 handled", built = true))
            assertEquals("Walking · 5 / 7 handled", page.progressLabel.text)
            assertEquals(
                listOf("S1", "S2", WALK_PENDING_GROUP),
                page.steps
                    .rows()
                    .filterIsInstance<WalkListRow.Group>()
                    .map { it.id },
            )

            page.activate(page.steps.rows().first())
            val board = page.canvas.board
            assertEquals(listOf(walkNoteId("S1"), WalkedFixture.DECL), board.cards.map { it.id })
            assertEquals(WalkedFixture.DECL, board.focused)
            assertTrue(
                "The step's hunks unfold under it",
                page.steps.rows().filterIsInstance<WalkListRow.Hunk>().any {
                    it.hunk.id ==
                        WalkedFixture.A
                },
            )
            assertTrue(page.trail.components.isNotEmpty())

            page.canvas.openGroup(WalkedFixture.DECL, WalkGroupKey(WalkRelation.CAUSES, LinkDirection.OUTGOING))
            assertTrue(WalkedFixture.A in board && WalkedFixture.B in board)
            page.canvas.openGroup(WalkedFixture.A, WalkGroupKey(WalkRelation.SAME_EDIT, LinkDirection.SYMMETRIC))
            assertEquals("B is revealed, not opened twice", 4, board.cards.size)
            assertEquals(WalkedFixture.B, board.focused)

            // A later snapshot keeps the cards; one whose hunk changed is dropped.
            page.show(WalkthroughContent(WalkedFixture.finished, files, built = true))
            assertEquals(4, board.cards.size)
            assertTrue(
                page
                    .steps
                    .rows()
                    .filterIsInstance<WalkListRow.Group>()
                    .last()
                    .flagged,
            )
            assertTrue(page.messageLabel.text.contains("budget"))
            val edited =
                files.map {
                    if (it.path ==
                        "src/B.kt"
                    ) {
                        reviewFile("src/B.kt", "@@ -7,3 +7,3 @@ fun b\n fun b() {\n-    x()\n+    y()\n }\n")
                    } else {
                        it
                    }
                }
            page.show(
                WalkthroughContent(
                    Walkthrough.pending(
                        dev.insight.diff.walk
                            .walkHunks(edited),
                    ),
                    edited,
                ),
            )
            assertFalse(WalkedFixture.B in board)
            assertTrue(WalkedFixture.A in board)
        } finally {
            Disposer.dispose(page)
        }
    }

    fun testTheCanvasPaintsCardsAndOffersDiffAndContextNavigation() {
        val opened = mutableListOf<Pair<String, WallLine?>>()
        val contexts = mutableListOf<Pair<String, WallLine?>>()
        val canvas =
            WalkCanvas(
                null,
                WalkCanvasActions(
                    openDiff = { hunk, line -> opened += hunk.id to line },
                    showContext = { hunk, line, _ -> contexts += hunk.id to line },
                ),
            )
        try {
            canvas.setSize(1200, 900)
            canvas.show(WalkedFixture.finished, files)
            paint(canvas)
            canvas.openStep("S1")
            canvas.openAllLinked(WalkedFixture.DECL)
            assertEquals(
                setOf(walkNoteId("S1"), WalkedFixture.DECL, WalkedFixture.A, WalkedFixture.B, WalkedFixture.TEST),
                canvas.board.cards
                    .map { it.id }
                    .toSet(),
            )
            canvas.openStep("unlinked")
            canvas.openStepHunks("unlinked")
            assertTrue(WalkedFixture.LOGO in canvas.board && WalkedFixture.MOVED in canvas.board)
            canvas.reveal(WalkedFixture.DECL, glide = false)
            paint(canvas)
            canvas.dispatchEvent(
                MouseEvent(canvas, MouseEvent.MOUSE_CLICKED, 0, 0, canvas.width / 2, canvas.height / 2, 2, false, MouseEvent.BUTTON1),
            )
            assertEquals(WalkedFixture.DECL, opened.single().first)
            canvas.dispatchEvent(
                MouseEvent(canvas, MouseEvent.MOUSE_RELEASED, 0, 0, canvas.width / 2, canvas.height / 2, 1, true, MouseEvent.BUTTON3),
            )
            assertEquals(opened.single(), contexts.single())
            canvas.dispatchEvent(
                MouseEvent(canvas, MouseEvent.MOUSE_RELEASED, 0, 0, canvas.width / 2, canvas.height / 2, 1, false, MouseEvent.BUTTON3),
            )
            assertEquals("Only a platform popup trigger opens the picker", 1, contexts.size)
            canvas.zoomTo(0.2)
            paint(canvas)
            canvas.fit()
            assertTrue(canvas.zoom <= 1.0)
            paint(canvas)
            canvas.clear()
            assertTrue(canvas.board.isEmpty)
            paint(canvas)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testContextOnAStepNoteCardUsesTheStepsRootHunk() {
        val contexts = mutableListOf<String>()
        val canvas = WalkCanvas(null, WalkCanvasActions(showContext = { hunk, _, _ -> contexts += hunk.id }))
        try {
            canvas.setSize(1200, 900)
            canvas.show(WalkedFixture.finished, files)
            paint(canvas)
            canvas.openStep("S1")
            val note = walkNoteId("S1")
            canvas.reveal(note, glide = false)
            paint(canvas)
            val rect = canvas.board.card(note)!!.rect
            val x = ((rect.x - canvas.cameraX) * canvas.zoom).toInt() + 4
            val y = ((rect.y - canvas.cameraY) * canvas.zoom).toInt() + 4
            canvas.dispatchEvent(MouseEvent(canvas, MouseEvent.MOUSE_RELEASED, 0, 0, x, y, 1, true, MouseEvent.BUTTON3))
            assertEquals(listOf(WalkedFixture.finished.step("S1")!!.rootHunk), contexts)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testSelectingHunkRowsShowsLinksBetweenOpenCards() {
        val page = WalkthroughPage(null, null, WalkthroughActions())
        try {
            val walkthrough = WalkedFixture.finished
            page.show(WalkthroughContent(walkthrough, files, built = true))
            page.activate(page.steps.rows().first())
            val rows =
                page.steps
                    .rows()
                    .filterIsInstance<WalkListRow.Hunk>()
                    .associateBy { it.hunk.id }
            page.activate(rows.getValue(WalkedFixture.A))
            val board = page.canvas.board
            assertEquals(listOf(WalkEdge(WalkedFixture.DECL, WalkedFixture.A, null)), board.edges)
            assertEquals(WalkedFixture.A, board.focused)
            assertFalse(WalkedFixture.B in board)
            assertFalse(WalkedFixture.TEST in board)

            page.activate(rows.getValue(WalkedFixture.B))
            assertEquals(3, board.edges.size)
            page.canvas.openGroup(WalkedFixture.A, WalkGroupKey(WalkRelation.SAME_EDIT, LinkDirection.SYMMETRIC))
            assertEquals(3, board.edges.size)

            page.show(
                WalkthroughContent(walkthrough.copy(links = walkthrough.links.filterNot { it.to == WalkedFixture.A }), files, built = true),
            )
            assertEquals(2, board.edges.size)
        } finally {
            Disposer.dispose(page)
        }
    }

    fun testThePaintedNoteHasAHitTargetForItsMarkdownLink() {
        val canvas = WalkCanvas(project, highlight = false)
        try {
            canvas.setSize(1200, 900)
            val step =
                WalkedFixture.finished.steps
                    .first()
                    .copy(explanation = "[the caller](src/A.kt#L6)")
            canvas.show(WalkedFixture.finished.copy(steps = listOf(step)), files)
            canvas.openStep(step.id)
            val noteId = walkNoteId(step.id)
            canvas.reveal(noteId, glide = false)
            awaitLinkTooltip(canvas, noteId, "The painted note exposes the file and line target")
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testEmptySpaceAndAltDraggingPanWhileTheWheelScrollsAndZooms() {
        val canvas = WalkCanvas(null)
        try {
            canvas.setSize(800, 600)

            fun mouse(
                id: Int,
                x: Int,
                y: Int,
                modifiers: Int = 0,
            ) = canvas.dispatchEvent(MouseEvent(canvas, id, 0, modifiers, x, y, 1, false, MouseEvent.BUTTON1))

            fun wheel(modifiers: Int) =
                canvas.dispatchEvent(
                    MouseWheelEvent(
                        canvas,
                        MouseEvent.MOUSE_WHEEL,
                        0,
                        modifiers,
                        10,
                        10,
                        0,
                        false,
                        MouseWheelEvent.WHEEL_UNIT_SCROLL,
                        3,
                        1,
                    ),
                )
            val held = InputEvent.BUTTON1_DOWN_MASK
            mouse(MouseEvent.MOUSE_PRESSED, 400, 300, held)
            assertEquals(Cursor.MOVE_CURSOR, canvas.cursor.type)
            mouse(MouseEvent.MOUSE_DRAGGED, 350, 280, held)
            assertEquals(50.0, canvas.cameraX, 1e-9)
            assertEquals(20.0, canvas.cameraY, 1e-9)
            mouse(MouseEvent.MOUSE_RELEASED, 350, 280)

            wheel(0)
            assertEquals(20.0 + JBUI.scale(48), canvas.cameraY, 1e-9)
            wheel(InputEvent.SHIFT_DOWN_MASK)
            assertEquals(50.0 + JBUI.scale(48), canvas.cameraX, 1e-9)
            wheel(InputEvent.CTRL_DOWN_MASK)
            assertTrue("Wheeling down with Ctrl zooms out", canvas.zoom < 1.0)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testEachPartOfAPaintedCanvasSaysWhatClickingItDoes() {
        val canvas = WalkCanvas(null)
        try {
            canvas.setSize(1600, 1200)
            canvas.show(WalkedFixture.finished, files)
            canvas.openStep("S1")
            canvas.openAllLinked(WalkedFixture.DECL)
            canvas.zoomTo(0.6)
            canvas.fit()
            paint(canvas)

            val tooltips = HashSet<String>()
            for (x in 0 until canvas.width step 4) {
                for (y in 0 until canvas.height step 4) {
                    canvas.getToolTipText(MouseEvent(canvas, MouseEvent.MOUSE_MOVED, 0, 0, x, y, 0, false))?.let(tooltips::add)
                }
            }
            assertTrue(tooltips.toString(), "Double-click to open the diff at this line" in tooltips)
            assertTrue(tooltips.toString(), tooltips.any { "src/User.kt · lines 1–3 · class Users · double-click to open the diff" in it })
            assertTrue(tooltips.toString(), "Analyzed and linked in a step" in tooltips)
            assertTrue(tooltips.toString(), tooltips.any { "Open this step's root and note beside this card" in it })
            assertTrue(tooltips.toString(), tooltips.any { "calls the renamed function" in it })
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testCanvasNavigationKeysMoveTheCamera() {
        val canvas = WalkCanvas(null)
        try {
            canvas.setSize(800, 600)

            fun press(stroke: String) {
                val key = canvas.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(stroke))
                assertNotNull("Missing binding for $stroke", key)
                canvas.actionMap.get(key).actionPerformed(null)
            }
            press("DOWN")
            val afterDown = canvas.cameraY
            assertTrue(afterDown > 0)
            press("PAGE_DOWN")
            assertTrue(canvas.cameraY > afterDown)
            press("shift PAGE_UP")
            assertTrue(canvas.cameraX < 0)
            canvas.show(WalkedFixture.finished, files)
            canvas.openStep("S1")
            press("ctrl HOME")
            val bounds = canvas.board.bounds()!!
            assertTrue(canvas.cameraX < bounds.x)
            assertTrue(canvas.cameraY < bounds.y)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testStateKeepsTheWalkthroughOfItsRevisionOnly() {
        val state = DiffReviewState()
        state.update(ReviewSnapshot(files, emptyList()))
        assertNull(state.walkthrough)
        assertEquals(WalkedFixture.hunks.size, state.walkthroughOrPending.hunks.size)
        assertSame(state.walkthroughOrPending, state.walkthroughOrPending)
        val revision = state.revision
        assertTrue(state.setWalkthrough(revision, WalkedFixture.finished))
        assertSame(WalkedFixture.finished, state.walkthroughOrPending)
        assertEquals(walkTileStats(WalkedFixture.finished), walkTileStats(state.walkthrough))
        state.update(ReviewSnapshot(files.dropLast(1), emptyList()))
        assertNull("A changed diff hides the old walkthrough", state.walkthrough)
        assertFalse(state.setWalkthrough(revision, WalkedFixture.finished))
        state.show(CanvasTabKey.Walkthrough)
        assertTrue(state.isShown(CanvasTabKey.Walkthrough))
        state.clearNotes()
        assertFalse(state.isShown(CanvasTabKey.Walkthrough))
    }

    fun testCardsAndTheCanvasOpenTheirOwnChatsBesideTheCanvas() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        val asked = mutableListOf<String>()
        val chats =
            WallChats(project, scope, backend = { key ->
                object : ChatBackend {
                    override suspend fun reply(
                        messages: List<ChatMessage>,
                        onToolCall: suspend (ToolCallEvent) -> Unit,
                    ): String {
                        asked += key
                        return "ok"
                    }
                }
            }, welcome = { "" })
        val page = WalkthroughPage(project, scope, WalkthroughActions(chats = chats))
        try {
            page.card.setSize(1400, 900)
            page.show(WalkthroughContent(WalkedFixture.finished, files, built = true))
            page.openStep("S1")
            layout(page.card)
            page.canvas.setSize(900, 700)
            paint(page.canvas)
            assertEquals(WalkCanvasView(listOf(WalkedFixture.DECL), listOf("S1"), WalkedFixture.DECL), page.canvasView())

            page.toggleChat(WalkedFixture.DECL)
            assertEquals(WalkedFixture.DECL, page.shownChat())
            val window = page.chatWindow(WalkedFixture.DECL)!!
            assertTrue(
                "The dock shows the card's chat",
                generateSequence<java.awt.Component>(window) { it.parent }.any { it === page.card },
            )
            paint(page.canvas)
            window.send("What does this change cause?")
            PlatformTestUtil.waitWithEventsDispatching(
                "The card's chat answers",
                { asked.isNotEmpty() && !chats.busy(WalkedFixture.DECL) },
                10,
            )
            assertEquals(listOf(WalkedFixture.DECL), asked)
            assertTrue(chats.hasConversation(WalkedFixture.DECL))

            page.toggleChat(WALL_CANVAS_CHAT)
            assertEquals("One chat shows at a time", WALL_CANVAS_CHAT, page.shownChat())
            assertNull("A window without unsent text is released", page.chatWindow(WalkedFixture.DECL))
            page.toggleChat(WALL_CANVAS_CHAT)
            assertNull(page.shownChat())

            page.toggleChat(WalkedFixture.DECL)
            val reopened = page.chatWindow(WalkedFixture.DECL)!!
            assertTrue("The conversation outlives its window", chats.hasConversation(WalkedFixture.DECL))
            reopened.input.text = "Unsent question"
            page.toggleChat(WALL_CANVAS_CHAT)
            page.toggleChat(WalkedFixture.DECL)
            assertTrue("A window with unsent text is kept", page.chatWindow(WalkedFixture.DECL) === reopened)
        } finally {
            Disposer.dispose(page)
            Disposer.dispose(chats)
            scope.cancel()
        }
    }

    fun testTheReviewCanvasHostsTheWalkthroughPage() {
        val cards = DiffCanvasCards({})
        val canvas = NoteCanvas({}, {}, extension = cards).apply { setSize(1200, 800) }
        try {
            val content = WalkthroughContent(Walkthrough.unlinked(files), files, message = "No assistant is configured.")
            canvas.showNotes(cards, DiffCanvasContent(walkthrough = content))
            assertTrue(CanvasTabKey.Walkthrough in canvas.pageKeys)
            assertEquals("Walkthrough", canvas.pageTitle(CanvasTabKey.Walkthrough))
            val page = cards.walkthroughPage
            assertEquals(
                listOf("unlinked"),
                page.steps
                    .rows()
                    .filterIsInstance<WalkListRow.Group>()
                    .map { it.id },
            )
            assertTrue(cards.updateWalkthrough(content.copy(walkthrough = WalkedFixture.finished, message = null, built = true)))
            assertEquals(
                3,
                page.steps
                    .rows()
                    .filterIsInstance<WalkListRow.Group>()
                    .size,
            )
            page.openStep("S1")
            cards.updateWalkthroughSummaries(FileSummaries(texts = mapOf("src/User.kt" to "Declares the helper.")))
            assertTrue(page.summariesLink.isVisible)
            canvas.showNotes(cards, DiffCanvasContent(walkthrough = content))
            assertSame("One page lives across rebuilds", page, cards.walkthroughPage)
            canvas.showNotes(cards, DiffCanvasContent())
            assertFalse(CanvasTabKey.Walkthrough in canvas.pageKeys)
            assertFalse(cards.updateWalkthrough(content))
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testCardsToggleFileSummariesAndUpdateToolbar() {
        val page = WalkthroughPage(null, null, WalkthroughActions())
        try {
            page.card.setSize(1400, 900)
            page.show(
                WalkthroughContent(
                    WalkedFixture.finished,
                    files,
                    built = true,
                    summaries = FileSummaries(texts = mapOf("src/User.kt" to "Declares the renamed helper.")),
                ),
            )
            page.openStep("S1")
            page.canvas.openHunk(WalkedFixture.A)
            assertTrue(page.summariesLink.isVisible)
            assertEquals("Summaries", page.summariesLink.text)

            val initialHeight =
                page.canvas.board
                    .card(WalkedFixture.DECL)!!
                    .rect.height
            page.canvas.toggleSummary(WalkedFixture.DECL)
            assertTrue(page.canvas.showsSummary(WalkedFixture.DECL))
            assertTrue(
                page.canvas.board
                    .card(WalkedFixture.DECL)!!
                    .rect.height > initialHeight,
            )
            assertEquals("Hide summaries", page.summariesLink.text)

            page.canvas.focus(WalkedFixture.DECL)
            val key = page.canvas.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke("typed s"))
            assertNotNull(key)
            page.canvas.actionMap
                .get(key)
                .actionPerformed(null)
            assertFalse(page.canvas.showsSummary(WalkedFixture.DECL))
            assertEquals(
                initialHeight,
                page.canvas.board
                    .card(WalkedFixture.DECL)!!
                    .rect.height,
            )
            assertEquals("Summaries", page.summariesLink.text)

            page.canvas.toggleAllSummaries()
            assertTrue(page.canvas.showsSummary(WalkedFixture.DECL))
            assertFalse(page.canvas.showsSummary(WalkedFixture.A))
            assertEquals("Hide summaries", page.summariesLink.text)

            page.canvas.toggleAllSummaries()
            assertFalse(page.canvas.showsSummary(WalkedFixture.DECL))
        } finally {
            Disposer.dispose(page)
        }
    }

    fun testMissingSummaryRequestsGenerationAndUpdatesInPlace() {
        val requested = mutableListOf<String>()
        lateinit var page: WalkthroughPage
        var content = WalkthroughContent(WalkedFixture.finished, files, built = true)
        page =
            WalkthroughPage(
                null,
                null,
                WalkthroughActions(summarize = { path ->
                    requested += path
                    content = content.copy(summaries = FileSummaries(pending = setOf(path)))
                    page.show(content)
                    true
                }),
            )
        try {
            page.card.setSize(1400, 900)
            page.canvas.setSize(900, 700)
            page.show(content)
            page.openStep("S1")
            val baseHeight =
                page.canvas.board
                    .card(WalkedFixture.DECL)!!
                    .rect.height

            page.canvas.toggleSummary(WalkedFixture.DECL)
            assertEquals(listOf("src/User.kt"), requested)
            assertTrue(page.canvas.showsSummary(WalkedFixture.DECL))
            val pendingHeight =
                page.canvas.board
                    .card(WalkedFixture.DECL)!!
                    .rect.height
            assertTrue(pendingHeight > baseHeight)
            paint(page.canvas)

            content = content.copy(summaries = FileSummaries(texts = mapOf("src/User.kt" to "Line 1\nLine 2\nLine 3\nLine 4")))
            page.show(content)
            assertTrue(page.canvas.showsSummary(WalkedFixture.DECL))
            assertTrue(
                page.canvas.board
                    .card(WalkedFixture.DECL)!!
                    .rect.height > pendingHeight,
            )
            paint(page.canvas)
        } finally {
            Disposer.dispose(page)
        }
    }

    fun testPaintedCardSummaryHasAHitTargetForItsMarkdownLink() {
        val canvas = WalkCanvas(project, highlight = false)
        try {
            canvas.setSize(1200, 900)
            canvas.show(WalkedFixture.finished, files)
            canvas.updateSummaries(FileSummaries(texts = mapOf("src/User.kt" to "[the caller](src/A.kt#L6)")))
            canvas.openStep("S1")
            canvas.toggleSummary(WalkedFixture.DECL)
            canvas.reveal(WalkedFixture.DECL, glide = false)
            awaitLinkTooltip(canvas, WalkedFixture.DECL, "The painted card summary exposes the file and line target")
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testListAndCanvasSupportKeyboardActivationAndCtrlTabTraversal() {
        val page = WalkthroughPage(null, null, WalkthroughActions())
        try {
            page.card.setSize(1400, 900)
            page.show(WalkthroughContent(WalkedFixture.finished, files, built = true))
            val firstGroup = page.steps.rows().first() as WalkListRow.Group
            assertFalse(firstGroup.expanded)
            page.steps.list.selectedIndex = 0
            val event = java.awt.event.ActionEvent(page.steps.list, 0, null)
            page.steps.list.actionMap
                .get("walkthrough-list-expand")
                .actionPerformed(event)
            assertTrue((page.steps.rows().first() as WalkListRow.Group).expanded)
            page.steps.list.actionMap
                .get("walkthrough-list-collapse")
                .actionPerformed(event)
            assertFalse((page.steps.rows().first() as WalkListRow.Group).expanded)
            page.steps.list.actionMap
                .get("walkthrough-list-activate-enter")
                .actionPerformed(event)
            assertTrue(
                page.canvas.board.cards
                    .isNotEmpty(),
            )
            // Plain Tab steps through cards, so only Ctrl+Tab may move focus away.
            assertEquals(
                setOf(AWTKeyStroke.getAWTKeyStroke(KeyEvent.VK_TAB, InputEvent.CTRL_DOWN_MASK)),
                page.canvas.getFocusTraversalKeys(KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS),
            )
            assertEquals(
                setOf(AWTKeyStroke.getAWTKeyStroke(KeyEvent.VK_TAB, InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK)),
                page.canvas.getFocusTraversalKeys(KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS),
            )
            assertNotNull(page.canvas.getActionForKeyStroke(KeyStroke.getKeyStroke("typed F")))
            assertNotNull(page.canvas.getActionForKeyStroke(KeyStroke.getKeyStroke("typed S")))
        } finally {
            Disposer.dispose(page)
        }
    }
}

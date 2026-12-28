package dev.insight.review.ui

import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.JBUI
import dev.insight.context.ContextKeys
import dev.insight.context.ContextSummaryActions
import dev.insight.graph.RelationKind
import dev.insight.linkedtext.LinkedTextLinks
import dev.insight.linkedtext.LinkedTextPane
import dev.insight.llm.Completion
import dev.insight.model.CodeFile
import dev.insight.model.SummaryKind
import dev.insight.prompts.Prompts
import dev.insight.review.CodeSnippet
import dev.insight.review.ReviewLineChart
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewVocabulary
import dev.insight.review.Summary
import dev.insight.review.TreeBrief
import dev.insight.review.TreeBriefPrompts
import dev.insight.review.TreeBriefer
import dev.insight.review.TreeBriefs
import dev.insight.review.TreeConnectionOccurrence
import dev.insight.review.TreeConnectionSite
import dev.insight.review.TreeFileConnections
import dev.insight.review.buildSummaryTree
import dev.insight.settings.PromptSettings
import dev.insight.testing.runBlockingWithTimeout
import dev.insight.testing.selfAndDescendants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.awt.Cursor
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JButton
import javax.swing.JLabel

class TreeBoardConnectionsTest : LightJavaCodeInsightFixtureTestCase() {
    private fun snippets(site: TreeConnectionSite): List<TreeConnectionOccurrence> {
        val request = CoroutineScope(Dispatchers.Default).async { site.withSnippets() }
        try {
            PlatformTestUtil.waitWithEventsDispatching("Connection snippets should load", { request.isCompleted }, 10)
            return runBlockingWithTimeout { request.await() }
        } finally {
            request.cancel()
        }
    }

    fun testConnectionWindowShowsEachOccurrenceBriefBesideItsSnippets() {
        val load = CompletableDeferred<Unit>()
        val target = CodeSnippet(1, 1, listOf("class B {}"))
        val site =
            TreeConnectionSite(
                1,
                1,
                listOf(
                    TreeConnectionOccurrence(RelationKind.CALL, 1, 1),
                    TreeConnectionOccurrence(RelationKind.REFERENCE, 2, 1),
                ),
            ).apply {
                snippets = { occurrences ->
                    load.await()
                    occurrences.map { occurrence ->
                        val line = checkNotNull(occurrence.fromLine)
                        val text = if (line == 1) "B.run();" else "B value;"
                        occurrence.copy(fromSnippet = CodeSnippet(line, line, listOf(text)), toSnippet = target)
                    }
                }
            }
        val briefs = listOf("calls `B.run`", "declares a `B` value")
        val panel =
            TreeConnectionPreviewPanel(
                "src/A.java",
                "src/B.java",
                site,
                pinned = true,
                project = project,
                briefing =
                    TreeConnectionBriefing(
                        link = { _, _, edge -> "uses `B`".also { edge.brief = it } },
                        occurrence = { _, _, edge, index -> briefs[index].also { edge.occurrenceBriefs[index] = it } },
                    ),
            )
        try {
            assertTrue(selfAndDescendants(panel).none { it is SnippetCodeView })
            load.complete(Unit)
            PlatformTestUtil.waitWithEventsDispatching("Snippets appear after loading", {
                selfAndDescendants(panel).count { it is SnippetCodeView } == 4
            }, 10)
            val cards = selfAndDescendants(panel).filter { it.name == "charts-tree-connection-occurrence" }
            assertEquals(2, cards.size)
            val lines =
                cards.map { card ->
                    selfAndDescendants(card).filterIsInstance<TreeConnectionBriefLine>().single()
                }
            assertTrue(lines.none { it.isVisible })
            selfAndDescendants(panel).filterIsInstance<JButton>().single { it.name == "charts-tree-summarize-connection" }.doClick()
            PlatformTestUtil.waitWithEventsDispatching("Occurrence briefs appear", {
                lines.all { it.text in briefs }
            }, 10)

            for ((index, card) in cards.withIndex()) {
                val children = selfAndDescendants(card)
                val location = "A.java:${index + 1} → B.java:1"
                assertTrue(children.filterIsInstance<JLabel>().any { it.text == location })
                assertEquals(2, children.count { it is SnippetCodeView })
                assertTrue(lines[index].isVisible)
                assertEquals(briefs[index], children.filterIsInstance<LinkedTextPane>().single().markdown)
            }
        } finally {
            panel.cancelRequests()
        }
    }

    private fun withResolvedApiConnections(test: (NoteCanvas, TreeBoardPanel, List<String>) -> Unit) {
        val api = "api/Api.java"
        val client = "client/Client.java"
        val model = "model/Model.java"
        val imported = "model/Imported.java"
        myFixture.addFileToProject("outside/Outside.java", "package outside; public class Outside {}")
        val files =
            mapOf(
                api to
                    """
                    package api;
                    import model.Imported;
                    import outside.Outside;
                    public class Api {
                        public static void run() { new model.Model(); new model.Model(); }
                    }
                    """.trimIndent(),
                client to
                    """
                    package client;
                    import api.Api;
                    class Client {
                        void run() {
                            Api.run();
                            Api.run();
                        }
                    }
                    """.trimIndent(),
                model to "package model; public class Model {}",
                imported to "package model;\n\npublic class Imported {}",
            ).map { (path, source) ->
                val psi = myFixture.addFileToProject(path, source)
                CodeFile(path, psi.virtualFile.path, source)
            }
        val opened = mutableListOf<String>()
        val canvas = NoteCanvas({ opened += it }, {}, project = project, vocabulary = ReviewVocabulary.CODE)

        try {
            canvas.setSize(1200, 800)
            canvas.showNotes(CanvasState(emptyList(), charts = treeChartsCard(ReviewSummaries(buildSummaryTree(files)))))
            val initial = selfAndDescendants(canvas).filterIsInstance<TreeBoardPanel>().single()
            assertNull(initial.connectionButtonScreenBounds("api"))
            initial.clickRowAction(checkNotNull(initial.connectionButtonScreenBounds(api)))
            PlatformTestUtil.waitWithEventsDispatching(
                "Tree code connections should resolve",
                { initial.connectionSelection?.connections != null },
                20,
            )
            test(canvas, initial, opened)
        } finally {
            canvas.dispose()
        }
    }

    fun testFileButtonResolvesIncomingAndOutgoingConnectionsWithSnippets() {
        withResolvedApiConnections { _, board, opened ->
            val client = "client/Client.java"
            val model = "model/Model.java"
            val imported = "model/Imported.java"
            val connections = checkNotNull(board.connectionSelection?.connections)
            val incomingClient = checkNotNull(connections.incoming[client])
            val incomingClientSnippets = snippets(incomingClient)
            assertEquals(5, incomingClient.fromLine)
            assertEquals(5, incomingClient.toLine)
            assertEquals(3, incomingClient.totalOccurrences)
            assertEquals(
                listOf(
                    Triple(RelationKind.CALL, 5, 5),
                    Triple(RelationKind.CALL, 6, 5),
                    Triple(RelationKind.IMPORT, 2, 4),
                ),
                incomingClient.occurrences.map { Triple(it.kind, it.fromLine, it.toLine) },
            )
            assertTrue(
                incomingClientSnippets[0]
                    .fromSnippet
                    ?.lines
                    ?.any { it.contains("Api.run();") } == true,
            )
            assertTrue(
                incomingClientSnippets[0]
                    .toSnippet
                    ?.lines
                    ?.any { it.contains("public static void run()") } == true,
            )
            assertTrue(
                incomingClientSnippets[2]
                    .fromSnippet
                    ?.lines
                    ?.any { it.contains("import api.Api;") } == true,
            )
            assertTrue(
                incomingClientSnippets[2]
                    .toSnippet
                    ?.lines
                    ?.any { it.contains("public class Api") } == true,
            )

            val outgoingModel = checkNotNull(connections.outgoing[model])
            val outgoingModelSnippets = snippets(outgoingModel)
            assertEquals(5, outgoingModel.fromLine)
            assertEquals(1, outgoingModel.toLine)
            assertTrue(outgoingModel.occurrences.isNotEmpty())
            assertTrue(
                outgoingModelSnippets
                    .first()
                    .fromSnippet
                    ?.lines
                    ?.any { it.contains("new model.Model()") } == true,
            )
            assertTrue(
                outgoingModelSnippets
                    .first()
                    .toSnippet
                    ?.lines
                    ?.any { it.contains("public class Model") } == true,
            )

            val outgoingImported = checkNotNull(connections.outgoing[imported])
            val outgoingImportedSnippets = snippets(outgoingImported)
            assertEquals(2, outgoingImported.fromLine)
            assertEquals(3, outgoingImported.toLine)
            assertEquals(RelationKind.IMPORT, outgoingImported.occurrences.single().kind)
            assertTrue(
                outgoingImportedSnippets
                    .single()
                    .fromSnippet
                    ?.lines
                    ?.any { it.contains("import model.Imported;") } == true,
            )
            assertTrue(
                outgoingImportedSnippets
                    .single()
                    .toSnippet
                    ?.lines
                    ?.any { it.contains("public class Imported") } == true,
            )
            assertTrue(opened.isEmpty())
        }
    }

    fun testConnectionsSurviveMetricChangesAndFoldsAndHighlightOnHoverUntilCleared() {
        withResolvedApiConnections { canvas, initial, opened ->
            val api = "api/Api.java"
            val client = "client/Client.java"

            fun status() = selfAndDescendants(canvas).filterIsInstance<JLabel>().single { it.name == "charts-tree-connections" }.text

            selfAndDescendants(canvas).filterIsInstance<JBTabbedPane>().single { it.name == "charts-lines-metric-tabs" }.selectedIndex = 1
            val resized = selfAndDescendants(canvas).filterIsInstance<TreeBoardPanel>().single()
            assertEquals(initial.connectionSelection, resized.connectionSelection)
            resized.toggleCollapsed("model")
            assertTrue(status().contains("2 hidden"))
            resized.toggleCollapsed("model")
            assertFalse(status().contains("hidden"))

            resized.canvas.setSize(900, 500)
            val gutter =
                resized.board.nodes.maxOf {
                    checkNotNull(resized.rowScreenBounds(it.entry.path)).let { bounds -> bounds.x + bounds.width }
                } + 10

            fun paintGutter(): IntArray {
                val image = BufferedImage(900, 500, BufferedImage.TYPE_INT_ARGB)
                val graphics = image.createGraphics()
                try {
                    resized.canvas.paint(graphics)
                } finally {
                    graphics.dispose()
                }
                return image.getRGB(gutter, 0, 900 - gutter, 500, null, 0, 900 - gutter)
            }
            val connected = paintGutter()
            val clientRow = checkNotNull(resized.rowScreenBounds(client))
            val incomingY = clientRow.centerY.toInt() - JBUI.scale(8)
            resized.moveOnBoard(gutter, incomingY)
            assertTrue(resized.tooltipAt(gutter, incomingY).contains("$client → $api"))
            assertFalse("Hover should highlight the incoming link", connected.contentEquals(paintGutter()))
            resized.leaveBoard()
            assertTrue(connected.contentEquals(paintGutter()))
            resized.pressBoardKey(KeyEvent.VK_C)
            assertNull(resized.connectionSelection)
            assertFalse("Connections should render to the right of the file rows", connected.contentEquals(paintGutter()))
            assertTrue(opened.isEmpty())
        }
    }

    fun testLinkWindowDocksBesideLinkedRowLikeSourcePreview() {
        val a = CodeFile("a.kt", "/src/a.kt", "val a = 1")
        val b = CodeFile("b.kt", "/src/b.kt", "val b = a")
        val chart = ReviewLineChart(buildSummaryTree(listOf(a, b)))
        val board = TreeBoardPanel(TreeBoardContent(chart, "Project"), TreeBoardViewState().apply { sourcePreview = true })
        val canvas = board.canvas
        canvas.setSize(1000, 500)
        board.connectionSelection =
            TreeConnectionSelection(
                a.path,
                TreeFileConnections(mapOf(b.path to TreeConnectionSite(3, 7)), mapOf(b.path to TreeConnectionSite(4, 9))),
            )
        val row = checkNotNull(board.rowScreenBounds(b.path))
        val x =
            board.board.nodes.maxOf {
                checkNotNull(board.rowScreenBounds(it.entry.path)).let { r -> r.x + r.width }
            } + JBUI.scale(12)

        val onLink = row.centerY.toInt() - JBUI.scale(8)
        try {
            // Hovering a link waits, then docks its window to the board's right edge, inside the canvas.
            board.moveOnBoard(x, onLink)
            assertNull(board.connectionPreview.activePanel)
            board.connectionPreview.flush()
            val window = checkNotNull(board.connectionPreview.activePanel)
            assertSame(canvas, window.parent)
            assertEquals(b.path to a.path, board.connectionPreview.activePair)
            assertFalse(board.connectionPreview.isPinned)
            assertEquals(canvas.width - JBUI.scale(TreeSourcePreviewController.MARGIN), window.bounds.x + window.bounds.width)
            assertTrue(
                "The window overlaps the linked row's height",
                window.y <= row.y + row.height && window.y + window.height >= row.y,
            )
            // The source preview steps aside while the link window holds the dock.
            assertTrue(board.sourcePreview.yielding)

            // Panning keeps the window steady rather than closing it.
            fun pan(rotation: Int) =
                canvas.dispatchEvent(
                    java.awt.event.MouseWheelEvent(
                        canvas,
                        MouseEvent.MOUSE_WHEEL,
                        0,
                        java.awt.event.InputEvent.SHIFT_DOWN_MASK,
                        x,
                        onLink,
                        0,
                        false,
                        java.awt.event.MouseWheelEvent.WHEEL_UNIT_SCROLL,
                        1,
                        rotation,
                    ),
                )
            pan(1)
            assertSame(window, board.connectionPreview.activePanel)
            pan(-1)

            // Clicking the link pins the same window; clicking it again unpins it.
            board.moveOnBoard(x, onLink)
            board.clickOnBoard(x, onLink)
            assertSame(window, board.connectionPreview.activePanel)
            assertTrue(board.connectionPreview.isPinned)
            assertTrue(window.isPinned)
            board.clickOnBoard(x, onLink)
            assertFalse(board.connectionPreview.isPinned)

            // Escape closes the link window first, and the source preview may return.
            board.clickOnBoard(x, onLink)
            board.pressBoardKey(KeyEvent.VK_ESCAPE)
            assertNull(board.connectionPreview.activePanel)
            assertNull(window.parent)
            assertFalse(board.sourcePreview.yielding)
            assertNotNull(board.connectionSelection)
        } finally {
            board.releasePreviews()
        }
    }

    fun testLinkHitAreaAndPickerPreserveDirection() {
        val a = CodeFile("a.kt", "/src/a.kt", "val a = 1")
        val b = CodeFile("b.kt", "/src/b.kt", "val b = a")
        val chart = ReviewLineChart(buildSummaryTree(listOf(a, b)))
        val incoming = TreeConnectionSite(3, 7)
        val outgoing = TreeConnectionSite(4, 9)
        val opened = mutableListOf<Triple<String, String, TreeConnectionSite>>()
        val board =
            TreeBoardPanel(
                TreeBoardContent(chart, "Project"),
                actions =
                    TreeBoardActions(openConnection = { from, to, site, _ ->
                        opened +=
                            Triple(from, to, site)
                    }),
            )
        val canvas = board.canvas
        canvas.setSize(800, 400)
        board.connectionSelection =
            TreeConnectionSelection(a.path, TreeFileConnections(mapOf(b.path to incoming), mapOf(b.path to outgoing)))
        val bounds = checkNotNull(board.rowScreenBounds(b.path))
        val x =
            board.board.nodes.maxOf {
                checkNotNull(board.rowScreenBounds(it.entry.path)).let { row -> row.x + row.width }
            } + JBUI.scale(12)

        // Four pixels beyond either horizontal stroke, including the gaps in the dashed incoming link.
        val incomingY = bounds.centerY.toInt() - JBUI.scale(8)
        val outgoingY = bounds.centerY.toInt() + JBUI.scale(8)
        board.moveOnBoard(x, incomingY)
        assertEquals(Cursor.HAND_CURSOR, canvas.cursor.type)
        assertTrue(board.tooltipAt(x, incomingY).contains("b.kt → a.kt"))

        // Left-clicking a link pins the snippet preview window rather than immediately opening the context picker.
        board.clickOnBoard(x, incomingY)
        assertTrue(board.connectionPreview.isPinned)
        assertEquals(b.path to a.path, board.connectionPreview.activePair)
        val preview = checkNotNull(board.connectionPreview.activePanel)
        assertTrue(opened.isEmpty())
        selfAndDescendants(preview)
            .filterIsInstance<ActionLink>()
            .single { it.name == "charts-tree-connection-open-context" }
            .doClick()
        assertNull(board.connectionPreview.activePanel)

        // Right-clicking a link directly opens the context picker for that link.
        board.rightClickOnBoard(x, outgoingY)
        assertEquals(listOf(Triple(b.path, a.path, incoming), Triple(a.path, b.path, outgoing)), opened)

        // Clearing selection also dismisses any pinned preview.
        canvas.dispatchEvent(board.boardEvent(MouseEvent.MOUSE_PRESSED, x, incomingY, MouseEvent.BUTTON1))
        canvas.dispatchEvent(board.boardEvent(MouseEvent.MOUSE_RELEASED, x, incomingY, MouseEvent.BUTTON1))
        board.clickOnBoard(x, incomingY)
        assertNotNull(board.connectionPreview.activePanel)
        board.connectionSelection = null
        assertNull(board.connectionPreview.activePanel)
        assertFalse(board.connectionPreview.isPinned)

        board.moveOnBoard(x, incomingY)
        assertEquals(Cursor.DEFAULT_CURSOR, canvas.cursor.type)
        assertNull(canvas.getToolTipText(board.boardEvent(MouseEvent.MOUSE_MOVED, x, incomingY)))
    }

    fun testLinkContextPickListsBothEndsAtTheirLinkedLines() {
        val a = CodeFile("a.kt", "/src/a.kt", "val a = 1")
        val b = CodeFile("b.kt", "/src/b.kt", "val b = a")

        val pick = treeConnectionPick(b, a, TreeConnectionSite(3, 7), emptyMap(), null)

        assertEquals(listOf(b.path, a.path), pick.candidates.single().files)
        assertEquals(listOf(b.absolutePath, a.absolutePath), pick.data[ContextKeys.LINKED_FILES]?.map { it.absolutePath })
        assertEquals(listOf(3..3, 7..7), pick.data[ContextKeys.LINKED_FILES]?.map { it.lines })
    }

    fun testConnectionsStartRightOfExpandedSummaryBlocks() {
        val a = CodeFile("a.kt", "/src/a.kt", "val a = 1")
        val b = CodeFile("b.kt", "/src/b.kt", "val b = a")
        val chart = ReviewLineChart(buildSummaryTree(listOf(a, b)))
        val site = TreeConnectionSite(1, 1)
        val board =
            TreeBoardPanel(
                TreeBoardContent(
                    chart,
                    "Project",
                    fileSummaries =
                        mapOf(
                            a.path to
                                "Adds a detailed diff summary explaining the validation and formatting changes across the file so the summary block extends well past the file row.",
                        ),
                    diffMode = true,
                ),
                TreeBoardViewState().apply { expandedSummaries = setOf(a.path) },
            )
        val canvas = board.canvas
        canvas.setSize(1000, 500)
        board.connectionSelection = TreeConnectionSelection(a.path, TreeFileConnections(emptyMap(), mapOf(b.path to site)))

        val aRow = checkNotNull(board.rowScreenBounds(a.path))
        val aSummary = checkNotNull(board.summaryBlockScreenBounds(a.path))
        assertTrue(aSummary.x + aSummary.width > aRow.x + aRow.width)

        val insideSummary = board.boardEvent(MouseEvent.MOUSE_MOVED, aSummary.centerX.toInt(), aSummary.centerY.toInt())
        assertNull(canvas.getToolTipText(insideSummary))
        assertTrue(board.tooltipAt(aSummary.x + aSummary.width + JBUI.scale(24), aSummary.centerY.toInt()).contains("a.kt → b.kt"))
    }

    fun testFocusModeReducesTreeToLinkedSubtreeAcrossTabsConnectionsAndExitPaths() {
        val api = "api/Api.java"
        val client = "client/Client.java"
        val model = "model/Model.java"
        val helper = "model/Helper.java"
        val unrelated = "unrelated/Other.java"
        val files =
            mapOf(
                api to
                    """
                    package api;
                    public class Api {
                        public static void run() { new model.Model(); }
                    }
                    """.trimIndent(),
                client to
                    """
                    package client;
                    import api.Api;
                    class Client {
                        void go() { Api.run(); }
                    }
                    """.trimIndent(),
                model to
                    """
                    package model;
                    public class Model {
                        public Model() { new Helper(); }
                    }
                    """.trimIndent(),
                helper to "package model; public class Helper {}",
                unrelated to "package unrelated; public class Other {}",
            ).map { (path, source) ->
                val psi = myFixture.addFileToProject(path, source)
                CodeFile(path, psi.virtualFile.path, source)
            }
        val canvas = NoteCanvas({}, {}, project = project, vocabulary = ReviewVocabulary.CODE)

        fun panel() = selfAndDescendants(canvas).filterIsInstance<TreeBoardPanel>().single()

        fun paths(board: TreeBoardPanel) = board.board.nodes.map { it.entry.path }

        fun clickFocus(
            board: TreeBoardPanel,
            path: String,
        ) {
            val button = checkNotNull(board.focusButtonScreenBounds(path))
            board.clickRowAction(button)
        }

        fun clickConnections(
            board: TreeBoardPanel,
            path: String,
        ) {
            val button = checkNotNull(board.connectionButtonScreenBounds(path))
            board.clickRowAction(button)
        }
        try {
            canvas.setSize(1200, 800)
            canvas.showNotes(CanvasState(emptyList(), charts = treeChartsCard(ReviewSummaries(buildSummaryTree(files)))))
            val initial = panel()

            // Root has no focus button; directories and files have non-overlapping focus & connection buttons.
            assertNull(initial.focusButtonScreenBounds(""))
            assertNotNull(initial.focusButtonScreenBounds("api"))
            val apiFocusBounds = checkNotNull(initial.focusButtonScreenBounds(api))
            val apiConnBounds = checkNotNull(initial.connectionButtonScreenBounds(api))
            assertFalse(apiFocusBounds.intersects(apiConnBounds))

            // Collapse `unrelated` beforehand; exiting focus mode should restore prior collapsed folders.
            initial.toggleCollapsed("unrelated")
            assertEquals(setOf("unrelated"), canvas.chartsView.tree.collapsed)

            // Focus on file `api/Api.java`: keeps api, client, model and their parent folders; hides helper and unrelated.
            clickFocus(initial, api)
            PlatformTestUtil.waitWithEventsDispatching(
                "Tree focus should resolve for file",
                { initial.focusSelection?.links != null },
                20,
            )
            assertEquals(listOf("", "client", client, "model", model, "api", api), paths(initial))

            val exitButton =
                selfAndDescendants(canvas)
                    .filterIsInstance<JButton>()
                    .single { it.name == "charts-tree-exit-focus" }
            assertTrue(exitButton.isVisible)
            val focusLabel =
                selfAndDescendants(canvas)
                    .filterIsInstance<JLabel>()
                    .single { it.name == "charts-tree-focus-status" }
            assertTrue(focusLabel.text.contains("Focused: $api"))

            // Focus persists across metric tab switches and composes with code connections.
            selfAndDescendants(canvas).filterIsInstance<JBTabbedPane>().single { it.name == "charts-lines-metric-tabs" }.selectedIndex = 1
            val afterTab = panel()
            assertEquals(listOf("", "model", model, "api", api, "client", client), paths(afterTab))
            clickConnections(afterTab, api)
            PlatformTestUtil.waitWithEventsDispatching(
                "Connections should resolve while focused",
                { afterTab.connectionSelection?.connections != null },
                20,
            )
            assertEquals(api, afterTab.connectionSelection?.path)

            // Exit via clicking the focus icon again.
            clickFocus(afterTab, api)
            assertNull(afterTab.focusSelection)
            assertFalse(selfAndDescendants(canvas).filterIsInstance<JButton>().single { it.name == "charts-tree-exit-focus" }.isVisible)
            assertTrue(paths(afterTab).containsAll(listOf("api", api, "model", model, helper, "unrelated")))
            // Prior collapsed directory `unrelated` is restored (its child `Other.java` remains hidden).
            assertFalse(unrelated in paths(afterTab))
            assertEquals(setOf("unrelated"), canvas.chartsView.tree.collapsed)

            // Focus on directory `model`: includes `model/Model.java`, `model/Helper.java`, and incoming `api/Api.java`.
            clickFocus(afterTab, "model")
            PlatformTestUtil.waitWithEventsDispatching(
                "Tree focus should resolve for directory",
                { afterTab.focusSelection?.links != null },
                20,
            )
            assertEquals(listOf("", "model", model, helper, "api", api), paths(afterTab))

            // Exit via "Show all" button.
            selfAndDescendants(canvas).filterIsInstance<JButton>().single { it.name == "charts-tree-exit-focus" }.doClick()
            assertNull(afterTab.focusSelection)
            assertFalse(unrelated in paths(afterTab))

            // Toggle focus on and off via `F` key, and exit via `Esc` key.
            afterTab.moveCursor(afterTab.board.indexOf(api))
            afterTab.pressBoardKey(KeyEvent.VK_F)
            PlatformTestUtil.waitWithEventsDispatching(
                "F key should enable focus",
                { afterTab.focusSelection?.links != null },
                20,
            )
            assertEquals(listOf("", "model", model, "api", api, "client", client), paths(afterTab))
            afterTab.pressBoardKey(KeyEvent.VK_F)
            assertNull(afterTab.focusSelection)

            afterTab.pressBoardKey(KeyEvent.VK_F)
            PlatformTestUtil.waitWithEventsDispatching(
                "F key should re-enable focus",
                { afterTab.focusSelection?.links != null },
                20,
            )
            afterTab.pressBoardKey(KeyEvent.VK_ESCAPE)
            assertNull(afterTab.focusSelection)
        } finally {
            canvas.dispose()
        }
    }

    fun testBriefButtonSummarizesFileAndLinksBesideRowsAndLinksStartAfterThem() {
        val api = "api/Api.java"
        val client = "client/Client.java"
        val model = "model/Model.java"
        val files =
            mapOf(
                api to "package api;\npublic class Api {\n    public static void run() { new model.Model(); }\n}",
                client to "package client;\nclass Client {\n    void go() { api.Api.run(); }\n}",
                model to "package model; public class Model {}",
            ).map { (path, source) ->
                val psi = myFixture.addFileToProject(path, source)
                CodeFile(path, psi.virtualFile.path, source)
            }
        val requests = AtomicInteger()
        val briefer =
            TreeBriefer({ request ->
                requests.incrementAndGet()
                val input = request.messages.last().content
                Completion(
                    when {
                        input.lineSequence().first().endsWith("Client.java") -> "calls `Api.run` to start at api/Api.java:L3"
                        else -> "- creates `Model` instances"
                    },
                )
            }, emptyList(), Prompts.BUNDLED)
        val tree = buildSummaryTree(files)
        val clientId = tree.scopeNode(client, SummaryKind.FILE)!!.id
        val clientSummary = Summary.plain("Starts the API\nfor clients")
        var summaries = ReviewSummaries(tree).summarize(mapOf(clientId to clientSummary))
        var fills = 0
        lateinit var canvas: NoteCanvas
        val actions =
            ContextSummaryActions({ _, _ -> true }, { path, kind ->
                assertEquals(api, path)
                assertEquals(SummaryKind.FILE, kind)
                fills++
                val id = tree.scopeNode(path, kind)!!.id
                canvas.updateCharts(treeChartsCard(summaries, pendingEntries = setOf(id)))
                javax.swing.SwingUtilities.invokeLater {
                    summaries = summaries.summarize(mapOf(id to Summary.plain("Starts the service\nand creates models")))
                    canvas.updateCharts(treeChartsCard(summaries))
                }
                true
            })
        canvas =
            NoteCanvas(
                {},
                {},
                project = project,
                vocabulary = ReviewVocabulary.CODE,
                summaryActions = SummaryCanvasActions(contextSummaryActions = actions, treeBriefer = { _ -> briefer }),
            )

        fun panel() = selfAndDescendants(canvas).filterIsInstance<TreeBoardPanel>().single()
        try {
            canvas.setSize(1200, 800)
            canvas.showNotes(CanvasState(emptyList(), charts = treeChartsCard(summaries)))
            var board = panel()
            assertNull(board.briefButtonScreenBounds("api"))
            val button = checkNotNull(board.briefButtonScreenBounds(api))
            assertFalse(button.intersects(checkNotNull(board.connectionButtonScreenBounds(api))))
            board.moveOnBoard(button)
            assertTrue(board.tooltipAt(button).contains("Summarize"))
            board.clickRowAction(button)
            PlatformTestUtil.waitWithEventsDispatching(
                "Briefs should finish",
                { panel().briefs?.let { !it.running && it.total == 3 } == true },
                20,
            )
            board = panel()
            // Clicking briefs also shows the file's links, so the briefs explain what is drawn.
            assertEquals(api, board.connectionSelection?.path)
            assertEquals(1, fills)
            assertEquals(2, requests.get())
            val summarizedClientSite =
                checkNotNull(
                    board.connectionSelection
                        ?.connections
                        ?.incoming
                        ?.get(client),
                )

            val apiBrief = board.canvas.briefSegments(api).single()
            assertEquals("Starts the service and creates models", apiBrief.text)
            val clientBrief = board.canvas.briefSegments(client).single()
            assertEquals("→ ", clientBrief.prefix)
            assertEquals("calls `Api.run` to start at api/Api.java:L3", clientBrief.text)
            val modelBrief = board.canvas.briefSegments(model).single()
            assertEquals("← ", modelBrief.prefix)
            assertEquals("creates `Model` instances", modelBrief.text)
            assertEquals(clientSummary, summaries.summary(clientId))
            assertNull(summaries.fileTexts[model])
            assertTrue(board.canvas.briefSegments("").isEmpty())
            assertTrue(
                selfAndDescendants(canvas)
                    .filterIsInstance<JLabel>()
                    .single { it.name == "charts-tree-connections" }
                    .text
                    .contains("Summarized"),
            )

            val clientRow = checkNotNull(board.rowScreenBounds(client))
            val y = clientRow.centerY.toInt()

            fun linkX(text: String): Int? =
                (clientRow.x + clientRow.width until clientRow.x + clientRow.width + JBUI.scale(600))
                    .firstOrNull { x -> board.tooltipAt(x, y).contains(text) }

            board.addNotify()
            try {
                PlatformTestUtil.waitWithEventsDispatching("Brief file and symbol links should resolve", {
                    linkX("Symbol: Api.run") != null && linkX("api/Api.java:L3") != null
                }, 20)
                val fileLinkX = checkNotNull(linkX("api/Api.java:L3"))
                board.moveOnBoard(fileLinkX, y)
                assertEquals(Cursor.HAND_CURSOR, board.canvas.cursor.type)
                board.clickOnBoard(fileLinkX, y)
                PlatformTestUtil.waitWithEventsDispatching("Clicking a brief link should open Api.java", {
                    FileEditorManager.getInstance(project).selectedFiles.any { it.path.endsWith(api) }
                }, 20)
            } finally {
                board.removeNotify()
            }

            // Connection routes start to the right of the longest row brief.
            val justAfterRows =
                board.board.nodes.maxOf { checkNotNull(board.rowScreenBounds(it.entry.path)).let { r -> r.x + r.width } } + JBUI.scale(12)
            assertFalse(board.tooltipAt(justAfterRows, clientRow.centerY.toInt() - JBUI.scale(4)).contains("→"))

            // Briefs survive a metric change, reuse cached results, and S toggles them off.
            selfAndDescendants(canvas).filterIsInstance<JBTabbedPane>().single { it.name == "charts-lines-metric-tabs" }.selectedIndex = 1
            val rebuilt = panel()
            assertEquals(board.briefs, rebuilt.briefs)
            rebuilt.moveCursor(rebuilt.board.indexOf(api))
            rebuilt.pressBoardKey(KeyEvent.VK_S)
            assertNull(rebuilt.briefs)
            rebuilt.pressBoardKey(KeyEvent.VK_S)
            PlatformTestUtil.waitWithEventsDispatching(
                "Cached briefs should reappear",
                { rebuilt.briefs?.running == false },
                20,
            )
            assertEquals(1, fills)
            assertEquals(2, requests.get())

            // Showing another file's links drops the briefs, which describe only the briefed file's links.
            checkNotNull(rebuilt.connectionButtonScreenBounds(client)).let {
                rebuilt.clickRowAction(it)
            }
            assertNull(rebuilt.briefs)
            PlatformTestUtil.waitWithEventsDispatching("Client links should resolve", {
                rebuilt.connectionSelection?.path == client && rebuilt.connectionSelection?.connections != null
            }, 20)
            assertSame(
                summarizedClientSite,
                rebuilt.connectionSelection
                    ?.connections
                    ?.outgoing
                    ?.get(api),
            )
            assertEquals("calls `Api.run` to start at api/Api.java:L3", summarizedClientSite.brief)

            // A new review revision with the same file scope retains the live-source graph and its cached briefs.
            canvas.showNotes(CanvasState(emptyList(), charts = treeChartsCard(summaries, revision = 1)))
            val refreshed = panel()
            checkNotNull(refreshed.connectionButtonScreenBounds(client)).let {
                refreshed.clickRowAction(it)
            }
            PlatformTestUtil.waitWithEventsDispatching("Links should resolve after review refresh", {
                refreshed.connectionSelection?.path == client && refreshed.connectionSelection?.connections != null
            }, 20)
            assertSame(
                summarizedClientSite,
                refreshed.connectionSelection
                    ?.connections
                    ?.outgoing
                    ?.get(api),
            )

            refreshed.clickRowAction(checkNotNull(refreshed.briefButtonScreenBounds(client)))
            PlatformTestUtil.waitWithEventsDispatching("Existing file and link summaries should reappear", {
                refreshed.briefs?.running == false
            }, 20)
            assertEquals(
                "Starts the API for clients",
                refreshed.canvas
                    .briefSegments(client)
                    .single()
                    .text,
            )
            assertEquals(
                clientBrief.text,
                refreshed.canvas
                    .briefSegments(api)
                    .single()
                    .text,
            )
            assertEquals(1, fills)
            assertEquals(2, requests.get())

            // Removing a file from the review scope discards the old graph, including links to that file.
            canvas.showNotes(
                CanvasState(
                    emptyList(),
                    charts =
                        treeChartsCard(
                            ReviewSummaries(buildSummaryTree(files.filter { it.path != client })),
                            revision = 2,
                        ),
                ),
            )
            val narrower = panel()
            checkNotNull(narrower.connectionButtonScreenBounds(api)).let {
                narrower.clickRowAction(it)
            }
            PlatformTestUtil.waitWithEventsDispatching("Links should reflect the changed scope", {
                narrower.connectionSelection?.path == api && narrower.connectionSelection?.connections != null
            }, 20)
            assertFalse(checkNotNull(narrower.connectionSelection?.connections).incoming.containsKey(client))
        } finally {
            canvas.dispose()
        }
    }

    fun testLinkWindowBriefShowsBesideItsRowWithoutBulkBriefsAndEachSummarizeCreatesAClient() {
        val api = "api/Api.java"
        val client = "client/Client.java"
        val model = "model/Model.java"
        val files =
            mapOf(
                api to "package api;\npublic class Api {\n    public static void run() { new model.Model(); }\n}",
                client to "package client;\nclass Client {\n    void go() { api.Api.run(); }\n}",
                model to "package model; public class Model {}",
            ).map { (path, source) ->
                val psi = myFixture.addFileToProject(path, source)
                CodeFile(path, psi.virtualFile.path, source)
            }
        val requests = AtomicInteger()
        val clients = AtomicInteger()
        val changedPrompt = "Describe the link using the name of the method being called."
        val newBriefer = { prompts: Prompts ->
            clients.incrementAndGet()
            TreeBriefer({ request ->
                requests.incrementAndGet()
                val input = request.messages.last().content
                val system = request.messages.first().content
                val text =
                    when {
                        !input.lineSequence().first().endsWith("Client.java") -> "creates `Model`"
                        system.contains(changedPrompt) -> "invokes `Api.run`"
                        else -> "calls `Api.run` to start"
                    }
                Completion(text)
            }, emptyList(), prompts)
        }
        val summaries = ReviewSummaries(buildSummaryTree(files))
        val canvas =
            NoteCanvas(
                {},
                {},
                project = project,
                vocabulary = ReviewVocabulary.CODE,
                summaryActions =
                    SummaryCanvasActions(
                        contextSummaryActions = ContextSummaryActions({ _, _ -> true }, { _, _ -> true }),
                        treeBriefer = newBriefer,
                    ),
            )

        fun panel() = selfAndDescendants(canvas).filterIsInstance<TreeBoardPanel>().single()
        val settings = PromptSettings.getInstance()
        val customization = settings.customization
        try {
            settings.update { it.withoutText(TreeBriefPrompts.LINK.id) }
            canvas.setSize(1200, 800)
            canvas.showNotes(CanvasState(emptyList(), charts = treeChartsCard(summaries)))
            panel().clickRowAction(checkNotNull(panel().connectionButtonScreenBounds(api)))
            PlatformTestUtil.waitWithEventsDispatching(
                "Api links should resolve",
                { panel().connectionSelection?.connections != null },
                20,
            )
            val board = panel()
            val connections = checkNotNull(board.connectionSelection?.connections)
            assertNull(board.briefs)

            fun summarizeButton(target: TreeConnectionTarget): JButton {
                board.connectionPreview.pin(target)
                val window = checkNotNull(board.connectionPreview.activePanel)
                return selfAndDescendants(window).filterIsInstance<JButton>().single { it.name == "charts-tree-summarize-connection" }
            }
            val clientLink = TreeConnectionTarget(client, api, checkNotNull(connections.incoming[client]), client)
            summarizeButton(clientLink).doClick()
            PlatformTestUtil.waitWithEventsDispatching(
                "The window's brief should show beside its row",
                { board.canvas.briefSegments(client).isNotEmpty() },
                20,
            )
            assertEquals(
                "calls `Api.run` to start",
                board.canvas
                    .briefSegments(client)
                    .single()
                    .text,
            )
            // Only the window's link shows: the file itself and its other links were not summarized.
            assertFalse(checkNotNull(board.briefs).requested)
            assertTrue(board.canvas.briefSegments(api).isEmpty())
            assertTrue(board.canvas.briefSegments(model).isEmpty())
            assertEquals(1, clients.get())

            board.connectionPreview.hide()
            assertFalse(summarizeButton(clientLink).isVisible)
            board.connectionPreview.hide()
            settings.update { it.withText(TreeBriefPrompts.LINK, changedPrompt) }
            val summarizeAgain = summarizeButton(clientLink)
            assertTrue(summarizeAgain.isVisible)
            assertEquals(1, clients.get())
            summarizeAgain.doClick()
            PlatformTestUtil.waitWithEventsDispatching(
                "The edited prompt should replace the brief beside the row",
                {
                    val segments = board.canvas.briefSegments(client)
                    segments.singleOrNull()?.text == "invokes `Api.run`"
                },
                20,
            )

            // The next Summarize action creates its own client, so it follows changed settings.
            summarizeButton(TreeConnectionTarget(api, model, checkNotNull(connections.outgoing[model]), model)).doClick()
            PlatformTestUtil.waitWithEventsDispatching(
                "The second window's brief should show beside its row",
                { board.canvas.briefSegments(model).isNotEmpty() },
                20,
            )
            assertEquals(
                "creates `Model`",
                board.canvas
                    .briefSegments(model)
                    .single()
                    .text,
            )
            assertEquals(3, clients.get())
            assertEquals(3, requests.get())
        } finally {
            settings.update { customization }
            canvas.dispose()
        }
    }

    fun testLinkBriefMeasuresItsHeightAtTheAllocatedWidth() {
        val line = TreeConnectionBriefLine("brief", project, project.service<LinkedTextLinks>().coroutineScope, 520) {}
        line.show(TreeBrief.Ready(List(30) { "word$it" }.joinToString(" ")))
        val pane = selfAndDescendants(line).filterIsInstance<LinkedTextPane>().single()
        PlatformTestUtil.waitWithEventsDispatching("The brief should render", {
            pane.document.getText(0, pane.document.length).contains("word29")
        }, 20)
        val wide = line.preferredSize.height
        line.setBounds(0, 0, JBUI.scale(520), wide)
        assertEquals(wide, line.preferredSize.height)
        line.setBounds(0, 0, JBUI.scale(200), wide)
        assertTrue(line.preferredSize.height > wide)
    }

    fun testBriefsAlignPerDirectoryWithLeaderLinesAndFullRowHoverBand() {
        val shortA = CodeFile("dirA/a.kt", "/src/dirA/a.kt", "val a = 1")
        val longA =
            CodeFile(
                "dirA/very_long_target_file_name_for_alignment.kt",
                "/src/dirA/very_long_target_file_name_for_alignment.kt",
                "val l = 1",
            )
        val targetA = CodeFile("dirA/target.kt", "/src/dirA/target.kt", "val t = 1")
        val shortB = CodeFile("dirB/b.kt", "/src/dirB/b.kt", "val b = 1")
        val chart = ReviewLineChart(buildSummaryTree(listOf(shortA, longA, targetA, shortB)))
        val board = TreeBoardPanel(TreeBoardContent(chart, "Project"))
        board.setSize(1200, 600)
        board.doLayout()
        board.canvas.setSize(1200, 600)

        val site = TreeConnectionSite(1, 1)
        board.connectionSelection =
            TreeConnectionSelection(
                targetA.path,
                TreeFileConnections(
                    incoming = mapOf(shortA.path to site, shortB.path to site),
                    outgoing = mapOf(longA.path to site),
                ),
            )
        board.briefs =
            TreeBriefs(
                path = targetA.path,
                file = TreeBrief.Ready("Coordinates dirA flow"),
                incoming =
                    mapOf(
                        shortA.path to TreeBrief.Ready("Calls target"),
                        shortB.path to TreeBrief.Ready("Calls target from dirB"),
                    ),
                outgoing = mapOf(longA.path to TreeBrief.Ready("Reads aligned helper")),
            )

        val shortABriefX = checkNotNull(board.briefStartScreenX(shortA.path))
        val longABriefX = checkNotNull(board.briefStartScreenX(longA.path))
        val targetABriefX = checkNotNull(board.briefStartScreenX(targetA.path))
        val shortBBriefX = checkNotNull(board.briefStartScreenX(shortB.path))

        assertEquals(longABriefX, shortABriefX)
        assertEquals(longABriefX, targetABriefX)
        assertTrue("Separate directory should align tighter ($shortBBriefX < $shortABriefX)", shortBBriefX < shortABriefX)

        val aRow = checkNotNull(board.rowScreenBounds(shortA.path))

        val rowY = aRow.centerY.toInt()
        val before = board.canvas.paintedImage()
        val background = before.getRGB(0, rowY)
        val gap = (aRow.x + aRow.width + JBUI.scale(8))..(shortABriefX - JBUI.scale(8))
        assertFalse(gap.isEmpty())
        assertTrue("A leader line joins the row to its brief", gap.any { before.getRGB(it, rowY) != background })

        board.moveOnBoard(shortABriefX + JBUI.scale(12), aRow.centerY.toInt())
        assertEquals(shortA.path, board.hoveredPath)

        val bandX = checkNotNull(board.rowScreenBounds("")).x.coerceAtLeast(0)
        val bandY = aRow.y + JBUI.scale(4)
        assertFalse(
            "Hovering a brief highlights its whole row",
            before.getRGB(bandX, bandY) == board.canvas.paintedImage().getRGB(bandX, bandY),
        )
    }

    fun testMetricNumbersPaintLeftOfTheRowsAndHoverTheirRow() {
        val a = CodeFile("src/a.kt", "/src/dir/a.kt", "one\ntwo\nthree\n")
        val b = CodeFile("b.kt", "/src/b.kt", "four\n")
        val chart = ReviewLineChart(buildSummaryTree(listOf(a, b)))
        val board = TreeBoardPanel(TreeBoardContent(chart, "Project"))
        board.setSize(900, 400)
        board.doLayout()
        board.canvas.setSize(900, 400)

        val rootRow = checkNotNull(board.rowScreenBounds(""))
        val image = board.canvas.paintedImage()
        val rowY = rootRow.centerY.toInt()
        val background = image.getRGB(0, rowY)
        assertTrue(
            "The root's metric is painted left of its row",
            (0 until rootRow.x - JBUI.scale(4)).any { image.getRGB(it, rowY) != background },
        )

        val aRow = checkNotNull(board.rowScreenBounds("src/a.kt"))
        board.moveOnBoard(rootRow.x - JBUI.scale(16), aRow.centerY.toInt())
        assertEquals("src/a.kt", board.hoveredPath)
    }
}

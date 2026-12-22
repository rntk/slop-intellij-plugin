package dev.insight.review.ui

import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.CodeFile
import dev.insight.codereview.DeepTopicSource
import dev.insight.codereview.DeepTopicSpan
import dev.insight.codereview.DeepTopicsKey
import dev.insight.codereview.DeepTopicsZoom
import dev.insight.codereview.deepTopicReasons
import dev.insight.review.RadarSymbolKind
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.reviewFingerprint
import dev.insight.ui.layoutZoomContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.event.MouseEvent
import java.awt.geom.Point2D
import java.awt.image.BufferedImage
import java.util.Collections
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

class DeepTopicsDocumentPanelTest : BasePlatformTestCase() {
    private val text = (1..30).joinToString("\n") { "line $it" }

    private fun atom(
        name: String,
        lines: IntRange,
        file: String = "src/A.kt",
        source: String = text,
    ) = DeepTopicSource(
        path = "$file#$name:${lines.first}",
        filePath = file,
        absolutePath = "/repo/$file",
        qualifiedName = name,
        symbolKind = RadarSymbolKind.FUNCTION,
        lines = lines,
        fileText = source,
        text = "",
        symbolCounts = null,
        fingerprint = name,
    )

    private val a = atom("read", 2..5)
    private val b = atom("render", 8..12)
    private val c = atom("load", 15..20)

    private fun content(extra: List<DeepTopicSource> = emptyList()): TopicsCard {
        val units = listOf(c, a, b) + extra
        val topics =
            ReviewTopics(units)
                .assign(a.path, "Storage > Read")
                .assign(b.path, "UI > Render")
                .assign(c.path, "Storage > Read")
        return TopicsCard(topics, deepTopicReasons(units, mapOf(a.path to "Reads rows")), canRun = false)
    }

    private fun panel(
        card: TopicsCard = content(),
        width: Int = 1400,
        height: Int = 600,
        memory: CameraMemory = CameraMemory(),
    ): DeepTopicsDocumentPanel {
        val state = ChangeTopicsViewState(mode = ChangeTopicsMode.DOCUMENT)
        return DeepTopicsDocumentPanel(card, state, state.outline(card), ChangeTopicActions({}, {}), memory = memory).apply {
            animated = false
            setSize(width, height)
        }
    }

    private fun descendants(container: Container): List<Component> =
        container.components.flatMap { listOf(it) + ((it as? Container)?.let(::descendants) ?: emptyList()) }

    private fun leafSpan(
        panel: DeepTopicsDocumentPanel,
        atom: DeepTopicSource,
    ): DeepTopicSpan = panel.document.spans.single { it.level == 1 && atom in it.atoms }

    private fun center(
        panel: DeepTopicsDocumentPanel,
        span: DeepTopicSpan,
    ): Point {
        val card = panel.cardOnScreen(span)
        return Point(card.centerX.toInt(), card.centerY.toInt())
    }

    /** Where line [line] of the first file's code is on screen, a little into the code column. */
    private fun codePoint(
        panel: DeepTopicsDocumentPanel,
        atom: DeepTopicSource,
        line: Int = atom.lines.first,
    ): Point {
        val bounds = panel.codeBounds(0, atom.path)!!
        val view = panel.sourceView(0)!!
        val y = bounds.y + view.lineTop(line) - view.lineTop(atom.lines.first) + view.rowHeight / 2.0
        val screen = panel.screenOf(Point2D.Double(bounds.x + 30.0, y))
        return Point(screen.x.toInt(), screen.y.toInt())
    }

    private fun click(
        panel: DeepTopicsDocumentPanel,
        at: Point,
        count: Int = 1,
    ) {
        panel.dispatchEvent(
            MouseEvent(panel, MouseEvent.MOUSE_PRESSED, 0, MouseEvent.BUTTON1_DOWN_MASK, at.x, at.y, count, false, MouseEvent.BUTTON1),
        )
        panel.dispatchEvent(MouseEvent(panel, MouseEvent.MOUSE_RELEASED, 0, 0, at.x, at.y, count, false, MouseEvent.BUTTON1))
    }

    private fun move(
        panel: DeepTopicsDocumentPanel,
        at: Point,
    ) = panel.dispatchEvent(MouseEvent(panel, MouseEvent.MOUSE_MOVED, 0, 0, at.x, at.y, 0, false))

    private fun paint(panel: DeepTopicsDocumentPanel) {
        val image = BufferedImage(panel.width, panel.height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            panel.paint(graphics)
        } finally {
            graphics.dispose()
        }
    }

    fun testTheWholeFileShowsOnceWithCardsBesideTheLinesTheyClassify() {
        val panel = panel()
        assertEquals(30, panel.sourceView(0)!!.lineCount)
        assertEquals(
            listOf("storage > read", "ui > render", "storage > read"),
            panel.document.spans
                .filter { it.level == 1 }
                .map { it.identity },
        )
        for (atom in listOf(a, b, c)) {
            val code = panel.codeBounds(0, atom.path)!!
            val topic = panel.topicBounds(leafSpan(panel, atom).key)!!
            assertEquals(code.y + 1, topic.y)
            assertEquals(code.y + code.height - 1, topic.y + topic.height)
            assertEquals(code.x, topic.x)
            assertTrue(topic.width > code.width)
        }
    }

    fun testZoomingKeepsWhatIsUnderThePointerInCodeRailAndMargin() {
        val anchors =
            listOf<(DeepTopicsDocumentPanel) -> Point>(
                { codePoint(it, b, 9) },
                { center(it, leafSpan(it, b)) },
                { Point(200, 100) },
            )
        for (anchorOf in anchors) {
            val panel = panel(width = 700, height = 200)
            // Leave room on every side, so no zoom is held back by the document's edges.
            panel.navigate(DeepTopicsKey.PAGE_DOWN)
            repeat(2) { panel.navigate(DeepTopicsKey.RIGHT) }
            val anchor = anchorOf(panel)
            assertTrue("$anchor", anchor.x in 0 until 700 && anchor.y in 0 until 200)
            val before = panel.toDocument(anchor)
            for (zoom in listOf(1.73, 0.8, 1.3)) {
                panel.zoomTo(zoom, anchor)
                assertEquals(zoom, panel.camera.zoom, 1e-9)
                val after = panel.toDocument(anchor)
                assertEquals("$anchor at $zoom", before.y, after.y, 0.5)
                assertEquals("$anchor at $zoom", before.x, after.x, 0.5)
            }
        }
    }

    fun testZoomedOutTheRailAndMarginKeepTheirWidthWhileTheCodeShrinks() {
        val panel = panel()
        panel.zoomTo(1.0)
        val span = leafSpan(panel, b)
        val card = panel.cardOnScreen(span).width
        val code = panel.toScreen(panel.codeBounds(0, b.path)!!).width
        panel.zoomTo(0.25)
        assertEquals(card, panel.cardOnScreen(span).width, 0.5)
        assertEquals(code * 0.25, panel.toScreen(panel.codeBounds(0, b.path)!!).width, 0.5)
        panel.zoomTo(2.0)
        assertEquals(card * 2, panel.cardOnScreen(span).width, 0.5)
    }

    fun testClickingACardSelectsItAndFocusesItsCodeAndCard() {
        val panel = panel()
        val focused = mutableListOf<String>()
        panel.focusedTopic = { focused += it.key }
        val span = leafSpan(panel, b)
        click(panel, center(panel, span))
        assertEquals(listOf(span.key), focused)
        // A second click deselects without jumping.
        click(panel, center(panel, span))
        assertEquals(1, focused.size)
    }

    fun testHoveringACardHighlightsEveryDeclarationOfItsTopicAndHoveringCodeHighlightsItsCards() {
        val panel = panel()
        val view = panel.sourceView(0)!!
        val span = leafSpan(panel, a)
        move(panel, center(panel, span))
        assertEquals(listOf(a.lines, c.lines), view.bands.map { it.lines })
        paint(panel)
        assertEquals("deep-note", panel.shownNote()?.name)

        move(panel, codePoint(panel, b, 9))
        assertEquals(listOf(b.lines), view.bands.map { it.lines })
        paint(panel)
        // The reason sits beside the hovered declaration's first line.
        val note = panel.shownNote()!!
        assertEquals(codePoint(panel, b).y.toDouble(), note.y.toDouble(), view.rowHeight.toDouble())

        panel.dispatchEvent(MouseEvent(panel, MouseEvent.MOUSE_EXITED, 0, 0, -5, -5, 0, false))
        assertTrue(view.bands.isEmpty())
        assertEquals(null, panel.shownNote())
    }

    fun testSummaryNoteKeepsReadableSizeZoomedOutAndStaysInView() {
        val unit = atom("read", 2..5, source = text.lineSequence().take(5).joinToString("\n"))
        val topics = ReviewTopics(listOf(unit)).assign(unit.path, "Storage > Read")
        val card = TopicsCard(topics, deepTopicReasons(listOf(unit), emptyMap()), canRun = false)
        val tree = card.topicSummaries.tree
        val topic = tree.nodes.single { it.identity == "topic:storage > read" }
        val summary = "Loads rows from storage and converts their fields to display values. ".repeat(5).trim()
        val content = card.copy(topicSummaries = ReviewSummaries(tree, mapOf(topic.id to Summary(listOf(SummarySegment(summary))))))

        fun shownAt(zoom: Double): javax.swing.JComponent {
            val panel = panel(content)
            panel.zoomTo(zoom, Point(0, 0))
            move(panel, center(panel, leafSpan(panel, unit)))
            paint(panel)
            val note = panel.shownNote()!!
            assertTrue(note.y >= 0 && note.y + note.height <= panel.height)
            return note
        }

        val normal = shownAt(1.0)
        val overview = shownAt(0.25)
        val close = shownAt(2.0)
        assertTrue(overview.width > normal.width)
        assertTrue(close.width > normal.width)
        for ((base, scaled) in normal.components.zip(overview.components)) {
            assertTrue(scaled.font.size2D > base.font.size2D)
        }
        assertEquals(
            summary,
            overview.components
                .filterIsInstance<JTextArea>()
                .last()
                .text,
        )
    }

    fun testEditorHostShortcutsScrollZoomAndEscapeWalksBackThroughJumps() {
        val host = JPanel(BorderLayout()).apply { setSize(380, 195) }
        val document = panel(width = 360, height = 180)
        host.add(document.withScrollbars())
        layoutZoomContent(host)
        document.zoomTo(1.0)
        document.reset()
        val keys =
            CameraKeys(host).apply {
                target = document
                alwaysEnabled = true
            }

        fun press(key: String): Boolean {
            val shortcut = KeyboardShortcut(KeyStroke.getKeyStroke(key), null)
            val action = ActionUtil.getActions(host).single { shortcut in it.shortcutSet.shortcuts }
            val event = TestActionEvent.createTestEvent(action)
            action.update(event)
            if (event.presentation.isEnabled) action.actionPerformed(event)
            return event.presentation.isEnabled
        }
        try {
            assertTrue(host.isFocusable)
            assertFalse(press("ESCAPE"))
            assertTrue(press("DOWN"))
            val down = document.camera.y
            assertTrue(down > 0)
            assertTrue(press("RIGHT"))
            assertTrue(document.camera.x > 0)
            assertTrue(press("PAGE_DOWN"))
            assertTrue(document.camera.y > down)
            assertTrue(press("PAGE_UP"))
            assertEquals(down, document.camera.y, 0.5)
            assertTrue(press("HOME"))
            assertEquals(0.0, document.camera.y, 0.0)
            assertTrue(press("ctrl MINUS"))
            assertEquals(1 / DeepTopicsZoom.STEP, document.camera.zoom, 1e-9)

            document.zoomTo(0.5)
            val overview = document.camera
            document.focusTopic(leafSpan(document, b))
            assertEquals(DeepTopicsZoom.FOCUS, document.camera.zoom, 0.0)
            assertTrue(press("ESCAPE"))
            assertEquals(overview, document.camera)
            // Back walks the history instead of toggling.
            assertFalse(press("ESCAPE"))
        } finally {
            keys.dispose()
        }
    }

    fun testSourceBlocksShareOneCodeColumnWithTheRailBesideIt() {
        val wideFile = atom("read", 2..5, "src/B.kt", text + "\n" + "x".repeat(180))
        val panel = panel(content(listOf(wideFile)))
        val narrow = panel.codeBounds(0, a.path)!!
        val wide = panel.codeBounds(1, wideFile.path)!!
        assertEquals(narrow.width, wide.width)
        val view = panel.sourceView(1)!!
        assertTrue(narrow.width >= view.preferredSize.width)
        val narrowCard = panel.topicBounds(leafSpan(panel, a).key)!!
        val wideCard =
            panel.topicBounds(
                panel.document.spans
                    .single { wideFile in it.atoms }
                    .key,
            )!!
        assertEquals(narrowCard.x + narrowCard.width, wideCard.x + wideCard.width)
    }

    fun testRebuildingTheCardKeepsTheCameraAndTheWayBack() {
        val content = content()
        val builder =
            TopicsCanvasCard(
                ReviewVocabulary.CODE,
                ReviewedFiles(),
                SourceCanvasActions(),
                SummaryCanvasActions(),
                TopicCanvasActions(),
                TopicsCanvasActions({}, {}, {}, { _, _ -> }, { _, _ -> }, {}),
            )
        builder.view.mode = ChangeTopicsMode.DOCUMENT
        val memory = CameraMemory()
        val panels = mutableListOf<DeepTopicsDocumentPanel>()

        fun rebuild(): DeepTopicsDocumentPanel {
            val card = builder.card(content, false, null, null, DocumentCameraHost(memory) { panels += it as DeepTopicsDocumentPanel })
            card.setSize(480, 230)
            layoutZoomContent(card)
            return panels.last().apply { animated = false }
        }
        try {
            val first = rebuild()
            first.zoomTo(0.6)
            first.focusTopic(leafSpan(first, b))
            val focused = first.camera
            assertTrue(first.hasReturnPoint)
            builder.view.showOnlyUnviewed = true
            val second = rebuild()
            assertEquals(focused, second.camera)
            assertTrue(second.hasReturnPoint)
            second.back()
            assertEquals(0.6, second.camera.zoom, 1e-9)
        } finally {
            builder.dispose()
        }
    }

    fun testDeferredSourcesLoadInTheBackgroundAndRebuildsReadNothing() {
        val reads = Collections.synchronizedList(mutableListOf<Boolean>())
        val file =
            CodeFile.deferred(
                path = "src/D.kt",
                absolutePath = "/repo/src/D.kt",
                fingerprint = reviewFingerprint("code", "src/D.kt", text),
                chunks = emptyList(),
                stamp = 1,
                length = text.length.toLong(),
                fileTypeName = null,
                lineCount = 30,
                textLength = text.length,
                utf8Size = text.length,
                store = null,
            ) {
                reads += SwingUtilities.isEventDispatchThread()
                text
            }
        val unit =
            DeepTopicSource(
                path = "src/D.kt#read:2",
                filePath = file.path,
                absolutePath = file.absolutePath,
                qualifiedName = "read",
                symbolKind = RadarSymbolKind.FUNCTION,
                lines = 2..5,
                fileText = null,
                text = null,
                symbolCounts = null,
                fingerprint = "read",
                sourceFile = file,
            )
        // Creating the atom hashes its text; forget that read and the cached text.
        reads.clear()
        file.dropText()
        val topics = ReviewTopics(listOf(unit)).assign(unit.path, "Storage > Read")
        val content = TopicsCard(topics, deepTopicReasons(listOf(unit), emptyMap()), canRun = false)
        var card: JPanel? = null
        lateinit var builder: TopicsCanvasCard

        fun rebuild() {
            card = builder.card(content, false, null, null)
        }
        builder =
            TopicsCanvasCard(
                ReviewVocabulary.CODE,
                ReviewedFiles(),
                SourceCanvasActions(),
                SummaryCanvasActions(),
                TopicCanvasActions(),
                TopicsCanvasActions({}, {}, {}, { _, _ -> }, { _, _ -> }, ::rebuild),
                project,
            )
        builder.view.mode = ChangeTopicsMode.DOCUMENT

        fun document() = descendants(card!!).filterIsInstance<DeepTopicsDocumentPanel>().singleOrNull()
        try {
            rebuild()
            assertNull(document())
            assertTrue(descendants(card!!).any { it.name == "topics-loading-source" })
            // A rebuild while loading replaces the load instead of losing it.
            rebuild()
            PlatformTestUtil.waitWithEventsDispatching("The document should appear", { document() != null }, 10)
            assertEquals(text, document()!!.document.files.single().text)
            assertTrue(reads.isNotEmpty())
            assertFalse("Sources must not be read on the EDT", true in reads)

            reads.clear()
            file.dropText()
            rebuild()
            assertNotNull("A loaded document rebuilds at once", document())
            assertTrue(reads.isEmpty())
        } finally {
            builder.dispose()
        }
    }

    fun testSyntaxHighlightingPopulatesAndIsSharedByRebuiltDocuments() {
        val javaText = "class A {\n\t/* note */\n    int x = 1;\n}\n"
        val unit = atom("A", 1..4, file = "src/A.java", source = javaText)
        val topics = ReviewTopics(listOf(unit)).assign(unit.path, "Model > Class")
        val cardContent = TopicsCard(topics, deepTopicReasons(listOf(unit), emptyMap()), canRun = false)
        val state = ChangeTopicsViewState(mode = ChangeTopicsMode.DOCUMENT)
        val outline = state.outline(cardContent)
        val highlights = SourceSyntaxHighlights(project)
        try {
            val first = DeepTopicsDocumentPanel(cardContent, state, outline, ChangeTopicActions({}, {}), project, highlights)
            val view = first.sourceView(0)!!
            PlatformTestUtil.waitWithEventsDispatching("Syntax highlights should arrive", { view.syntaxSpans != null }, 5)
            val spans = view.syntaxSpans!!
            assertTrue("keyword styled", spans[0].any { it.from == 0 && it.to == 5 })
            assertTrue("comment styled", spans[1].any { it.from == 4 && it.to == 14 })

            first.setSize(800, 400)
            paint(first)

            val second = DeepTopicsDocumentPanel(cardContent, state, outline, ChangeTopicActions({}, {}), project, highlights)
            assertEquals(spans, second.sourceView(0)!!.syntaxSpans)

            val edited = SourceTextView("interface A {}", 0, 1.0)
            highlights.attach(unit.filePath, edited)
            PlatformTestUtil.waitWithEventsDispatching("Edited source should be highlighted", { edited.syntaxSpans != null }, 5)
            assertTrue(edited.syntaxSpans!![0].any { it.from == 0 && it.to == 9 })
            assertSame(spans, view.syntaxSpans)
        } finally {
            Disposer.dispose(highlights)
        }
    }

    fun testClickingACodeBlockFocusesItAtOnceAndDoubleClicksDoNothingMore() {
        val opened = mutableListOf<String>()
        val focused = mutableListOf<Pair<Int, DeepTopicSource>>()
        val card = content()
        val state = ChangeTopicsViewState(mode = ChangeTopicsMode.DOCUMENT)
        val panel =
            DeepTopicsDocumentPanel(card, state, state.outline(card), ChangeTopicActions({ opened += it }, {})).apply {
                animated = false
                setSize(1400, 600)
            }
        panel.focusedCode = { file, atom -> focused += file to atom }

        click(panel, codePoint(panel, b))
        assertEquals(listOf(0 to b), focused)

        // Clicking lines outside any declaration does nothing.
        click(panel, codePoint(panel, b, 6))
        assertEquals(1, focused.size)

        // The second click of a double click neither opens the file nor focuses again.
        click(panel, codePoint(panel, a), count = 2)
        assertEquals(emptyList<String>(), opened)
        assertEquals(1, focused.size)
    }

    fun testFocusingFromAnOverviewZoomsToReadingSizeAndShowsTheBlockBelowTheHeader() {
        val longText = (1..130).joinToString("\n") { "line $it" }
        val tiny = atom("tiny", 40..41, source = longText)
        val huge = atom("huge", 50..125, source = longText)
        val units = listOf(tiny, huge)
        val topics =
            ReviewTopics(units)
                .assign(tiny.path, "Core > Tiny")
                .assign(huge.path, "Core > Huge")
        val cardContent = TopicsCard(topics, deepTopicReasons(units, emptyMap()), canRun = false)
        val panel = panel(cardContent, width = 1400, height = 400)

        // A small block clicked in the overview grows in place under the pointer.
        panel.zoomTo(0.4)
        val tinyPoint = codePoint(panel, tiny)
        val under = panel.toDocument(tinyPoint)
        click(panel, tinyPoint)
        assertEquals(DeepTopicsZoom.FOCUS, panel.camera.zoom, 0.0)
        assertEquals(tinyPoint.y.toDouble(), panel.screenOf(under).y, 1.0)
        panel.back()
        assertEquals(0.4, panel.camera.zoom, 0.0)

        // A block taller than the view starts right below the sticky header, at any zoom above 100% it stays.
        panel.zoomTo(2.0)
        panel.focusCode(0, huge)
        assertEquals(2.0, panel.camera.zoom, 0.0)
        val top = panel.toScreen(panel.codeBounds(0, huge.path)!!).y
        assertTrue("$top", top > 0 && top < panel.height / 4)
        panel.back()

        // The card of the tall block lands the same way.
        panel.zoomTo(0.4)
        panel.reset()
        val span = leafSpan(panel, huge)
        val card = panel.cardOnScreen(span)
        assertTrue("$card", card.y + 5 < panel.height)
        click(panel, Point(card.centerX.toInt(), card.y.toInt() + 5))
        assertEquals(DeepTopicsZoom.FOCUS, panel.camera.zoom, 0.0)
        val cardTop = panel.toScreen(panel.topicBounds(span.key)!!).y
        assertTrue("$cardTop", cardTop > 0 && cardTop < panel.height / 3)
    }

    fun testPlainTextFileLeavesSyntaxSpansNull() {
        val plainUnit = atom("note", 1..2, file = "notes.txt", source = "class A\nnote\n")
        val plainCard =
            TopicsCard(
                ReviewTopics(listOf(plainUnit)).assign(plainUnit.path, "Docs > Notes"),
                deepTopicReasons(listOf(plainUnit), emptyMap()),
                canRun = false,
            )
        val javaUnit = atom("A", 1..2, file = "src/A.java", source = "class A {}\n")
        val javaCard =
            TopicsCard(
                ReviewTopics(listOf(javaUnit)).assign(javaUnit.path, "Model > Class"),
                deepTopicReasons(listOf(javaUnit), emptyMap()),
                canRun = false,
            )
        val state = ChangeTopicsViewState(mode = ChangeTopicsMode.DOCUMENT)
        val highlights = SourceSyntaxHighlights(project)
        try {
            val plainPanel =
                DeepTopicsDocumentPanel(plainCard, state, state.outline(plainCard), ChangeTopicActions({}, {}), project, highlights)
            val javaPanel =
                DeepTopicsDocumentPanel(javaCard, state, state.outline(javaCard), ChangeTopicActions({}, {}), project, highlights)
            val javaView = javaPanel.sourceView(0)!!
            PlatformTestUtil.waitWithEventsDispatching("Queued Java file should finish lexing", { javaView.syntaxSpans != null }, 5)
            assertNull(plainPanel.sourceView(0)!!.syntaxSpans)
        } finally {
            Disposer.dispose(highlights)
        }
    }
}

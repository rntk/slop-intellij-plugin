package dev.insight.review.ui

import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.DeepTopicSource
import dev.insight.codereview.DeepTopicsZoom
import dev.insight.codereview.deepTopicReasons
import dev.insight.review.RadarSymbolKind
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.ui.layoutZoomContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.KeyStroke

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
        zoom: Double = 1.0,
        card: TopicsCard = content(),
    ): DeepTopicsDocumentPanel {
        val state = ChangeTopicsViewState(mode = ChangeTopicsMode.DOCUMENT)
        return DeepTopicsDocumentPanel(card, state, state.outline(card), zoom, ChangeTopicActions({}, {}))
    }

    private fun descendants(container: Container): List<Component> =
        container.components.flatMap { listOf(it) + ((it as? Container)?.let(::descendants) ?: emptyList()) }

    private fun source(panel: DeepTopicsDocumentPanel) = descendants(panel).filterIsInstance<SourceTextView>().single()

    private fun cards(panel: DeepTopicsDocumentPanel) = panel.components.filter { it.name?.startsWith("deep-topic:") == true }

    fun testTheWholeFileShowsOnceWithCardsBesideTheLinesTheyClassify() {
        val panel = panel()
        val view = source(panel)
        assertEquals(30, view.lineCount)
        val section = panel.components.single { it.name == "deep-file:/repo/src/A.kt" }
        val leaf = cards(panel).filter { it.name!!.startsWith("deep-topic:1:") }
        assertEquals(
            listOf("deep-topic:1:storage > read", "deep-topic:1:ui > render", "deep-topic:1:storage > read"),
            leaf.map { it.name!!.substringBefore(":0:") },
        )
        panel.setSize(panel.preferredSize)
        panel.doLayout()
        section.doLayout()
        for ((card, atom) in leaf.zip(listOf(a, b, c))) {
            val top = section.y + view.y + view.lineTop(atom.lines.first)
            val bottom = section.y + view.y + view.lineTop(atom.lines.last) + view.rowHeight
            assertEquals(top + 1, card.y)
            assertEquals(bottom - 1, card.y + card.height)
        }
    }

    fun testZoomAnchorFindsTheSameLineAndColumnAtAnotherZoom() {
        fun laidOut(zoom: Double) =
            panel(zoom).apply {
                setSize(preferredSize)
                doLayout()
                components.forEach { it.doLayout() }
            }
        val before = laidOut(1.0)
        val view = source(before)
        val section = view.parent
        // A quarter into line 17, a third into the code column.
        val y = section.y + view.y + view.lineTop(17) + view.rowHeight / 4.0
        val x = section.x + section.width / 3.0
        val anchor = before.zoomAnchor(x, y)!!
        for (zoom in listOf(0.37, 1.73, 2.9)) {
            val after = laidOut(zoom)
            val afterView = source(after)
            val afterSection = afterView.parent
            val point = after.resolveZoomAnchor(anchor, 0.0)!!
            val expectedY = afterSection.y + afterView.y + afterView.lineTop(17) + afterView.rowHeight / 4.0
            assertEquals("zoom $zoom", expectedY, point.y, afterView.rowHeight * 0.05)
            assertEquals("zoom $zoom", afterSection.x + afterSection.width / 3.0, point.x, afterSection.width * 0.02)
        }
    }

    fun testClickingACardSelectsItAndAsksToFocusItsCodeAndCard() {
        val panel = panel()
        val focused = mutableListOf<String>()
        panel.focusTopic = { focused += it.key }
        val card = cards(panel).first { it.name!!.startsWith("deep-topic:1:ui > render") } as JComponent
        val click = { card.dispatchEvent(MouseEvent(card, MouseEvent.MOUSE_CLICKED, 0, 0, 1, 1, 1, false, MouseEvent.BUTTON1)) }
        click()
        val key = focused.single()
        val bounds = panel.topicBounds(key)!!
        assertEquals(card.y, bounds.y)
        assertEquals(card.height, bounds.height)
        assertEquals(card.x + card.width, bounds.x + bounds.width)
        assertTrue(bounds.x < card.x)
        // A second click deselects without jumping.
        click()
        assertEquals(1, focused.size)
    }

    fun testHoveringACardHighlightsEveryDeclarationOfItsTopicAndHoveringCodeHighlightsItsCards() {
        val panel = panel()
        val view = source(panel)
        val card = cards(panel).first { it.name!!.startsWith("deep-topic:1:storage > read") } as JComponent
        card.dispatchEvent(MouseEvent(card, MouseEvent.MOUSE_ENTERED, 0, 0, 1, 1, 0, false))
        assertEquals(listOf(a.lines, c.lines), view.bands.map { it.lines })
        assertTrue(panel.components.any { it.name == "deep-note" })

        card.dispatchEvent(MouseEvent(card, MouseEvent.MOUSE_EXITED, 0, 0, -5, -5, 0, false))
        assertTrue(view.bands.isEmpty())
        view.dispatchEvent(MouseEvent(view, MouseEvent.MOUSE_MOVED, 0, 0, 10, view.lineTop(9) + 1, 0, false))
        assertEquals(listOf(b.lines), view.bands.map { it.lines })
        // The reason sits beside the hovered declaration's first line.
        val note = panel.components.single { it.name == "deep-note" }
        val section = panel.components.single { it.name?.startsWith("deep-file:") == true }
        section.doLayout()
        assertEquals(section.y + view.y + view.lineTop(b.lines.first), note.y)
    }

    fun testZoomingOutEnlargesTitlesThatFitAndKeepsShortTitlesInsideTheirCards() {
        val normal = panel()
        val overview = panel(zoom = 0.5)
        val distant = panel(zoom = 0.25)

        fun title(card: Component) = descendants(card as Container).filterIsInstance<JLabel>().first()

        assertTrue(source(overview).font.size2D < source(normal).font.size2D)
        assertTrue(title(cards(overview).first()).font.size2D > title(cards(normal).first()).font.size2D)
        for (card in cards(distant).map { it as JComponent }) {
            assertTrue(title(card).preferredSize.height <= card.height - card.insets.top - card.insets.bottom)
        }
    }

    fun testSummaryTextAndCardScaleTogetherEvenWhenTheFileIsShort() {
        val unit = atom("read", 2..5, source = text.lineSequence().take(5).joinToString("\n"))
        val topics = ReviewTopics(listOf(unit)).assign(unit.path, "Storage > Read")
        val card = TopicsCard(topics, deepTopicReasons(listOf(unit), emptyMap()), canRun = false)
        val tree = card.topicSummaries.tree
        val topic = tree.nodes.single { it.identity == "topic:storage > read" }
        val summary = "Loads rows from storage and converts their fields to display values. ".repeat(5).trim()
        val content = card.copy(topicSummaries = ReviewSummaries(tree, mapOf(topic.id to Summary(listOf(SummarySegment(summary))))))

        fun shownAt(zoom: Double): JComponent {
            val panel = panel(zoom, content)
            val rail = cards(panel).single { it.name!!.startsWith("deep-topic:1:storage > read") }
            rail.dispatchEvent(MouseEvent(rail, MouseEvent.MOUSE_ENTERED, 0, 0, 1, 1, 0, false))
            panel.setSize(panel.preferredSize)
            layoutZoomContent(panel)
            val note = panel.components.single { it.name == "deep-note" } as JComponent
            assertTrue(note.y + note.height <= panel.height)
            for (line in note.components.filterIsInstance<JTextArea>()) {
                assertTrue(line.y + line.preferredSize.height <= note.height - note.insets.bottom)
            }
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

    fun testEditorHostShortcutsScrollAndEscapeReturnsAfterATopicJump() {
        val host = JPanel(BorderLayout()).apply { setSize(380, 195) }
        lateinit var navigation: DeepTopicsDocumentNavigation
        lateinit var document: DeepTopicsDocumentPanel
        lateinit var scroll: JScrollPane

        fun rebuild() {
            document = panel(navigation.zoom)
            scroll = JScrollPane(document)
            host.removeAll()
            host.add(scroll)
            navigation.attach(scroll)
            layoutZoomContent(host)
        }
        navigation = DeepTopicsDocumentNavigation(host, ::rebuild, {}).apply { animated = false }

        fun press(key: String): Boolean {
            val shortcut = KeyboardShortcut(KeyStroke.getKeyStroke(key), null)
            val action = ActionUtil.getActions(host).single { shortcut in it.shortcutSet.shortcuts }
            val event = TestActionEvent.createTestEvent(action)
            action.update(event)
            if (event.presentation.isEnabled) action.actionPerformed(event)
            return event.presentation.isEnabled
        }
        try {
            rebuild()
            assertTrue(host.isFocusable)
            assertFalse(press("ESCAPE"))
            assertTrue(press("DOWN"))
            val down = scroll.viewport.viewPosition.y
            assertTrue(down > 0)
            assertTrue(press("RIGHT"))
            val right = scroll.viewport.viewPosition.x
            assertTrue(right > 0)
            assertTrue(press("PAGE_DOWN"))
            assertTrue(scroll.viewport.viewPosition.y > down)
            assertTrue(press("PAGE_UP"))
            assertEquals(down, scroll.viewport.viewPosition.y)
            assertTrue(press("UP"))
            assertEquals(0, scroll.viewport.viewPosition.y)
            assertTrue(press("LEFT"))
            assertEquals(0, scroll.viewport.viewPosition.x)
            assertTrue(press("END"))
            assertEquals(scroll.viewport.viewSize.height - scroll.viewport.extentSize.height, scroll.viewport.viewPosition.y)
            assertTrue(press("HOME"))
            assertEquals(Point(), scroll.viewport.viewPosition)

            navigation.zoomTo(0.5)
            scroll.viewport.viewPosition = Point(right, down)
            val overview = scroll.viewport.viewPosition
            val rail = cards(document).first { it.name!!.startsWith("deep-topic:1:ui > render") }
            rail.dispatchEvent(MouseEvent(rail, MouseEvent.MOUSE_CLICKED, 0, 0, 1, 1, 1, false, MouseEvent.BUTTON1))
            val focusedZoom = navigation.zoom
            assertEquals(DeepTopicsZoom.FOCUS, focusedZoom, 0.0)
            assertTrue(press("ESCAPE"))
            assertEquals(0.5, navigation.zoom, 0.0)
            assertEquals(overview, scroll.viewport.viewPosition)
            assertTrue(press("ESCAPE"))
            assertEquals(focusedZoom, navigation.zoom, 0.0)
        } finally {
            navigation.dispose()
        }
    }

    fun testSourceBlocksFitEachFilesTextWithItsCardsBesideIt() {
        val wideFile = atom("read", 2..5, "src/B.kt", text + "\n" + "x".repeat(180))
        val panel = panel(card = content(listOf(wideFile)))
        panel.setSize(panel.preferredSize)
        layoutZoomContent(panel)
        val narrow = panel.components.single { it.name == "deep-file:/repo/src/A.kt" }
        val wide = panel.components.single { it.name == "deep-file:/repo/src/B.kt" }
        assertTrue(narrow.width < wide.width)
        val source = descendants(wide as Container).filterIsInstance<SourceTextView>().single()
        assertTrue(source.width >= source.preferredSize.width)
        val narrowKey =
            panel.document.spans
                .single { it.level == 1 && a in it.atoms }
                .key
        val wideKey =
            panel.document.spans
                .single { wideFile in it.atoms }
                .key
        val narrowCard = cards(panel).single { it.name!!.endsWith(":$narrowKey") }
        val wideCard = cards(panel).single { it.name!!.endsWith(":$wideKey") }
        assertEquals(narrowCard.x - (narrow.x + narrow.width), wideCard.x - (wide.x + wide.width))
    }

    fun testRebuildingDocumentRestoresBothScrollOffsetsOnFirstLayout() {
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

        fun rebuild() = builder.card(content, 1.0, JLabel(), false, null, null) {}

        fun layout(
            card: JComponent,
            width: Int = 480,
            height: Int = 230,
        ): JScrollPane {
            card.setSize(width, height)
            layoutZoomContent(card)
            return descendants(card).filterIsInstance<JScrollPane>().single()
        }
        try {
            val initial = layout(rebuild())
            val readingPosition = Point(180, 200)
            initial.viewport.viewPosition = readingPosition
            builder.view.showOnlyUnviewed = true
            rebuild() // A second refresh can arrive before this replacement has a size.
            val replacement = rebuild()
            layout(replacement, 0, 0)
            val restored = layout(replacement)
            assertEquals(readingPosition, restored.viewport.viewPosition)
            assertEquals(readingPosition.x, restored.horizontalScrollBar.value)
            assertEquals(readingPosition.y, restored.verticalScrollBar.value)

            val clamped = layout(rebuild(), 2400, 1600)
            assertEquals(Point(), clamped.viewport.viewPosition)
        } finally {
            builder.dispose()
        }
    }

    fun testShowingSummaryCardOutsideViewportDoesNotMoveCanvas() {
        val tail = atom("tail", 27..30)
        val units = listOf(a, b, c, tail)
        val topics =
            ReviewTopics(units)
                .assign(a.path, "Storage > Read")
                .assign(b.path, "UI > Render")
                .assign(c.path, "Storage > Read")
                .assign(tail.path, "Storage > Write")
        val cardContent =
            TopicsCard(
                topics,
                deepTopicReasons(
                    units,
                    mapOf(
                        a.path to "Reads rows",
                        tail.path to "Persists the updated state to disk after validation completes and notifies listeners",
                    ),
                ),
                canRun = false,
            )
        val builder =
            TopicsCanvasCard(
                ReviewVocabulary.CODE,
                ReviewedFiles(),
                SourceCanvasActions(),
                SummaryCanvasActions(),
                TopicCanvasActions(),
                TopicsCanvasActions({}, {}, {}, { _, _ -> }, { _, _ -> }, {}),
                stickHeadersToBodyViewport = true,
            )
        builder.view.mode = ChangeTopicsMode.DOCUMENT
        try {
            val root = builder.card(cardContent, 1.0, JLabel(), false, null, null) {}
            root.setSize(420, 220)
            layoutZoomContent(root)
            val scroll = descendants(root).filterIsInstance<JScrollPane>().single()
            val docPanel = descendants(root).filterIsInstance<DeepTopicsDocumentPanel>().single()
            val viewport = scroll.viewport

            // Scroll right so the left summary margin is completely outside the visible viewport.
            val scrollX = (docPanel.preferredSize.width - viewport.extentSize.width).coerceAtLeast(1)
            val initialPosition = Point(scrollX, 0)
            viewport.viewPosition = initialPosition
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            val settledPosition = viewport.viewPosition
            assertTrue("Expected horizontal scroll past the summary margin", settledPosition.x > 0)
            val initialSize = docPanel.preferredSize

            // Hover a rail card while the left margin is off-screen.
            val railCard = cards(docPanel).first { it.name!!.startsWith("deep-topic:1:ui > render") } as JComponent
            railCard.dispatchEvent(MouseEvent(railCard, MouseEvent.MOUSE_ENTERED, 0, 0, 1, 1, 0, false))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

            val cardNote = docPanel.components.single { it.name == "deep-note" }
            assertTrue("Summary card should stay outside the visible viewport", cardNote.x + cardNote.width <= viewport.viewRect.x)
            assertEquals(settledPosition, viewport.viewPosition)
            assertEquals(initialSize, docPanel.preferredSize)

            // Unhover and scroll to bottom-right, then hover the bottom-most declaration.
            railCard.dispatchEvent(MouseEvent(railCard, MouseEvent.MOUSE_EXITED, 0, 0, -5, -5, 0, false))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(settledPosition, viewport.viewPosition)
            assertEquals(initialSize, docPanel.preferredSize)

            val maxY = (viewport.viewSize.height - viewport.extentSize.height).coerceAtLeast(0)
            viewport.viewPosition = Point(settledPosition.x, maxY)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            val bottomPosition = viewport.viewPosition

            val view = source(docPanel)
            view.dispatchEvent(MouseEvent(view, MouseEvent.MOUSE_MOVED, 0, 0, 10, view.lineTop(tail.lines.first) + 1, 0, false))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

            val tailNote = docPanel.components.single { it.name == "deep-note" }
            assertTrue("Bottom summary card should stay outside the visible viewport", tailNote.x + tailNote.width <= viewport.viewRect.x)
            assertTrue("Bottom summary card should stay within document height", tailNote.y + tailNote.height <= initialSize.height)
            assertEquals(bottomPosition, viewport.viewPosition)
            assertEquals(initialSize, docPanel.preferredSize)

            view.dispatchEvent(MouseEvent(view, MouseEvent.MOUSE_EXITED, 0, 0, -5, -5, 0, false))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(bottomPosition, viewport.viewPosition)
            assertEquals(initialSize, docPanel.preferredSize)
        } finally {
            builder.dispose()
        }
    }

    fun testSyntaxHighlightingPopulatesAndCachesAcrossZoomRebuilds() {
        val javaText = "class A {\n\t/* note */\n    int x = 1;\n}\n"
        val unit = atom("A", 1..4, file = "src/A.java", source = javaText)
        val topics = ReviewTopics(listOf(unit)).assign(unit.path, "Model > Class")
        val cardContent = TopicsCard(topics, deepTopicReasons(listOf(unit), emptyMap()), canRun = false)
        val state = ChangeTopicsViewState(mode = ChangeTopicsMode.DOCUMENT)
        val outline = state.outline(cardContent)
        val highlights = SourceSyntaxHighlights(project)
        try {
            val first = DeepTopicsDocumentPanel(cardContent, state, outline, 1.0, ChangeTopicActions({}, {}), project, highlights)
            val view = source(first)
            PlatformTestUtil.waitWithEventsDispatching("Syntax highlights should arrive", { view.syntaxSpans != null }, 5)
            val spans = view.syntaxSpans!!
            assertTrue("keyword styled", spans[0].any { it.from == 0 && it.to == 5 })
            assertTrue("comment styled", spans[1].any { it.from == 4 && it.to == 14 })

            view.setSize(view.preferredSize)
            val image = BufferedImage(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), BufferedImage.TYPE_INT_ARGB)
            val graphics = image.createGraphics()
            try {
                view.paint(graphics)
            } finally {
                graphics.dispose()
            }

            val second = DeepTopicsDocumentPanel(cardContent, state, outline, 1.5, ChangeTopicActions({}, {}), project, highlights)
            assertEquals(spans, source(second).syntaxSpans)
        } finally {
            Disposer.dispose(highlights)
        }
    }

    fun testClickingACodeBlockAsksToFocusItAndDoubleClickingOpensIt() {
        val opened = mutableListOf<String>()
        val focused = mutableListOf<Pair<Int, DeepTopicSource>>()
        val card = content()
        val state = ChangeTopicsViewState(mode = ChangeTopicsMode.DOCUMENT)
        val panel = DeepTopicsDocumentPanel(card, state, state.outline(card), 1.0, ChangeTopicActions({ opened += it }, {}))
        panel.focusCode = { file, atom -> focused += file to atom }
        panel.codeClickDelay = 0
        panel.setSize(panel.preferredSize)
        layoutZoomContent(panel)
        val view = source(panel)
        val section = view.parent

        // Single click on a declaration line focuses that code block once no second click follows.
        view.dispatchEvent(
            MouseEvent(view, MouseEvent.MOUSE_CLICKED, 0, 0, 10, view.lineTop(b.lines.first) + 1, 1, false, MouseEvent.BUTTON1),
        )
        awaitPendingClicks { focused.isNotEmpty() }
        assertEquals(listOf(0 to b), focused)
        val bounds = panel.codeBounds(0, b.path)!!
        assertEquals(section.x, bounds.x)
        assertEquals(section.width, bounds.width)
        assertEquals(section.y + view.y + view.lineTop(b.lines.first), bounds.y)
        assertEquals(section.y + view.y + view.lineTop(b.lines.last) + view.rowHeight, bounds.y + bounds.height)

        // Clicking lines outside any declaration does nothing.
        view.dispatchEvent(MouseEvent(view, MouseEvent.MOUSE_CLICKED, 0, 0, 10, view.lineTop(1) + 1, 1, false, MouseEvent.BUTTON1))
        view.dispatchEvent(MouseEvent(view, MouseEvent.MOUSE_CLICKED, 0, 0, 10, view.lineTop(6) + 1, 1, false, MouseEvent.BUTTON1))
        assertEquals(1, focused.size)

        // A double click, whose first click arrives on its own, opens the declaration's file without focusing it.
        val y = view.lineTop(a.lines.first) + 1
        view.dispatchEvent(MouseEvent(view, MouseEvent.MOUSE_CLICKED, 0, 0, 10, y, 1, false, MouseEvent.BUTTON1))
        view.dispatchEvent(MouseEvent(view, MouseEvent.MOUSE_CLICKED, 0, 0, 10, y, 2, false, MouseEvent.BUTTON1))
        assertEquals(listOf(a.path), opened)
        awaitPendingClicks { false }
        assertEquals(1, focused.size)
    }

    /** Pumps the event queue until [done] or a short while has passed, so zero-delay click timers fire. */
    private fun awaitPendingClicks(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + if (done()) 0 else 300
        do {
            Thread.sleep(10)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        } while (!done() && System.currentTimeMillis() < deadline)
    }

    fun testClickingCodeBlocksAndTopicsAlwaysUsesFixedZoomAndScrollsToStart() {
        val longText = (1..130).joinToString("\n") { "line $it" }
        val tiny = atom("tiny", 2..3, source = longText)
        val huge = atom("huge", 10..120, source = longText)
        val units = listOf(tiny, huge)
        val topics =
            ReviewTopics(units)
                .assign(tiny.path, "Core > Tiny")
                .assign(huge.path, "Core > Huge")
        val cardContent = TopicsCard(topics, deepTopicReasons(units, emptyMap()), canRun = false)
        val state = ChangeTopicsViewState(mode = ChangeTopicsMode.DOCUMENT)

        val host = JPanel(BorderLayout()).apply { setSize(500, 220) }
        lateinit var navigation: DeepTopicsDocumentNavigation
        lateinit var document: DeepTopicsDocumentPanel
        lateinit var scroll: JScrollPane

        fun rebuild() {
            document = DeepTopicsDocumentPanel(cardContent, state, state.outline(cardContent), navigation.zoom, ChangeTopicActions({}, {}))
            document.codeClickDelay = 0
            scroll = JScrollPane(document)
            host.removeAll()
            host.add(scroll)
            navigation.attach(scroll)
            layoutZoomContent(host)
        }
        navigation = DeepTopicsDocumentNavigation(host, ::rebuild, {}).apply { animated = false }
        try {
            rebuild()

            // Clicking a tiny code block from zoomed-out view lands at fixed FOCUS zoom and scrolls to its start.
            navigation.zoomTo(0.4)
            val tinyView = source(document)
            tinyView.dispatchEvent(
                MouseEvent(
                    tinyView,
                    MouseEvent.MOUSE_CLICKED,
                    0,
                    0,
                    10,
                    tinyView.lineTop(tiny.lines.first) + 1,
                    1,
                    false,
                    MouseEvent.BUTTON1,
                ),
            )
            awaitPendingClicks { navigation.zoom == DeepTopicsZoom.FOCUS }
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(DeepTopicsZoom.FOCUS, navigation.zoom, 0.0)
            val tinyBounds = document.codeBounds(0, tiny.path)!!
            val maxYAfterTiny = (scroll.viewport.view.height - scroll.viewport.extentSize.height).coerceAtLeast(0)
            assertEquals((tinyBounds.y - document.focusTopInset(0)).coerceIn(0, maxYAfterTiny), scroll.viewport.viewPosition.y)
            navigation.back()
            assertEquals(0.4, navigation.zoom, 0.0)

            // Clicking a very tall code block from zoomed-in view lands at the exact same FOCUS zoom and scrolls to its start.
            navigation.zoomTo(2.0)
            val hugeView = source(document)
            hugeView.dispatchEvent(
                MouseEvent(
                    hugeView,
                    MouseEvent.MOUSE_CLICKED,
                    0,
                    0,
                    10,
                    hugeView.lineTop(huge.lines.first) + 1,
                    1,
                    false,
                    MouseEvent.BUTTON1,
                ),
            )
            awaitPendingClicks { navigation.zoom == DeepTopicsZoom.FOCUS }
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(DeepTopicsZoom.FOCUS, navigation.zoom, 0.0)
            val hugeBounds = document.codeBounds(0, huge.path)!!
            val maxYAfterHuge = (scroll.viewport.view.height - scroll.viewport.extentSize.height).coerceAtLeast(0)
            assertEquals((hugeBounds.y - document.focusTopInset(0)).coerceIn(0, maxYAfterHuge), scroll.viewport.viewPosition.y)
            navigation.back()
            assertEquals(2.0, navigation.zoom, 0.0)

            // Clicking the rail card for the tall block also lands at FOCUS zoom and scrolls to its start.
            navigation.zoomTo(0.4)
            val hugeCard = cards(document).first { it.name!!.startsWith("deep-topic:1:core > huge") }
            hugeCard.dispatchEvent(MouseEvent(hugeCard, MouseEvent.MOUSE_CLICKED, 0, 0, 1, 1, 1, false, MouseEvent.BUTTON1))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(DeepTopicsZoom.FOCUS, navigation.zoom, 0.0)
            val hugeTopicBounds =
                document.topicBounds(
                    document.document.spans
                        .first { it.level == 1 && huge in it.atoms }
                        .key,
                )!!
            val maxYAfterCard = (scroll.viewport.view.height - scroll.viewport.extentSize.height).coerceAtLeast(0)
            assertEquals((hugeTopicBounds.y - document.focusTopInset(0)).coerceIn(0, maxYAfterCard), scroll.viewport.viewPosition.y)
        } finally {
            navigation.dispose()
        }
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
                DeepTopicsDocumentPanel(plainCard, state, state.outline(plainCard), 1.0, ChangeTopicActions({}, {}), project, highlights)
            val javaPanel =
                DeepTopicsDocumentPanel(javaCard, state, state.outline(javaCard), 1.0, ChangeTopicActions({}, {}), project, highlights)
            val plainView = source(plainPanel)
            val javaView = source(javaPanel)
            PlatformTestUtil.waitWithEventsDispatching("Queued Java file should finish lexing", { javaView.syntaxSpans != null }, 5)
            assertNull(plainView.syntaxSpans)
        } finally {
            Disposer.dispose(highlights)
        }
    }
}

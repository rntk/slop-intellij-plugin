package dev.insight.review.ui

import dev.insight.codereview.DeepTopicSource
import dev.insight.codereview.deepTopicReasons
import dev.insight.review.RadarSymbolKind
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.ui.layoutZoomContent
import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JScrollPane
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class DeepTopicsDocumentPanelTest : BasePlatformTestCase() {
    private val text = (1..30).joinToString("\n") { "line $it" }

    private fun atom(name: String, lines: IntRange, file: String = "src/A.kt", source: String = text) = DeepTopicSource(
        path = "$file#$name:${lines.first}", filePath = file, absolutePath = "/repo/$file", qualifiedName = name,
        symbolKind = RadarSymbolKind.FUNCTION, lines = lines, fileText = source, text = "", symbolCounts = null, fingerprint = name,
    )

    private val a = atom("read", 2..5)
    private val b = atom("render", 8..12)
    private val c = atom("load", 15..20)

    private fun content(extra: List<DeepTopicSource> = emptyList()): TopicsCard {
        val units = listOf(c, a, b) + extra
        val topics = ReviewTopics(units)
            .assign(a.path, "Storage > Read")
            .assign(b.path, "UI > Render")
            .assign(c.path, "Storage > Read")
        return TopicsCard(topics, deepTopicReasons(units, mapOf(a.path to "Reads rows")), canRun = false)
    }

    private fun panel(zoom: Double = 1.0, card: TopicsCard = content()): DeepTopicsDocumentPanel {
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
        assertEquals(listOf("deep-topic:1:storage > read", "deep-topic:1:ui > render", "deep-topic:1:storage > read"),
            leaf.map { it.name!!.substringBefore(":0:") })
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
        val narrowKey = panel.document.spans.single { it.level == 1 && a in it.atoms }.key
        val wideKey = panel.document.spans.single { wideFile in it.atoms }.key
        val narrowCard = cards(panel).single { it.name!!.endsWith(":$narrowKey") }
        val wideCard = cards(panel).single { it.name!!.endsWith(":$wideKey") }
        assertEquals(narrowCard.x - (narrow.x + narrow.width), wideCard.x - (wide.x + wide.width))
    }

    fun testRebuildingDocumentRestoresBothScrollOffsetsOnFirstLayout() {
        val content = content()
        val builder = TopicsCanvasCard(ReviewVocabulary.CODE, ReviewedFiles(), SourceCanvasActions(), SummaryCanvasActions(),
            TopicCanvasActions(), TopicsCanvasActions({}, {}, {}, { _, _ -> }, { _, _ -> }, {}))
        builder.view.mode = ChangeTopicsMode.DOCUMENT
        fun rebuild() = builder.card(content, 1.0, JLabel(), false, null, null) {}
        fun layout(card: JComponent, width: Int = 480, height: Int = 230): JScrollPane {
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
        val topics = ReviewTopics(units)
            .assign(a.path, "Storage > Read")
            .assign(b.path, "UI > Render")
            .assign(c.path, "Storage > Read")
            .assign(tail.path, "Storage > Write")
        val cardContent = TopicsCard(
            topics,
            deepTopicReasons(units, mapOf(
                a.path to "Reads rows",
                tail.path to "Persists the updated state to disk after validation completes and notifies listeners",
            )),
            canRun = false,
        )
        val builder = TopicsCanvasCard(
            ReviewVocabulary.CODE, ReviewedFiles(), SourceCanvasActions(), SummaryCanvasActions(),
            TopicCanvasActions(), TopicsCanvasActions({}, {}, {}, { _, _ -> }, { _, _ -> }, {}),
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
}

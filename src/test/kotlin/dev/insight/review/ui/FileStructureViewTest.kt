package dev.insight.review.ui

import com.intellij.ui.components.ActionLink
import dev.insight.codereview.CodeFile
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.SummaryKind
import dev.insight.review.buildSummaryTree
import dev.insight.review.summarize
import dev.insight.testing.descendants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Container
import java.awt.geom.Point2D
import javax.swing.JTextArea

class FileStructureViewTest {
    @Test
    fun testNeighborTopicsSitOnRightAndSummariesFollowHoveredLinesAndCards() {
        val entry =
            CodeFile("Entry.kt", "/repo/Entry.kt", "fun run() {\n  orders.place()\n  mail.send()\n\n  orders.place(); mail.send()\n}\n")
        val orders = CodeFile("Orders.kt", "/repo/Orders.kt", "fun place() {}\n")
        val mail = CodeFile("Mail.kt", "/repo/Mail.kt", "fun send() {}\n")
        val files = listOf(entry, orders, mail)
        val tree = buildSummaryTree(files)
        val summaries =
            ReviewSummaries(tree).summarize(
                tree.nodes.filter { it.kind == SummaryKind.FILE }.associate {
                    it.id to
                        when (it.path) {
                            entry.path -> "Coordinates the application."
                            orders.path -> "Places an order."
                            else -> "Sends a message."
                        }
                },
            )
        val topics =
            ReviewTopics(
                files,
            ).assign(entry.path, "App>Entry").assign(orders.path, "Sales>Orders").assign(mail.path, "Messaging>Mail")
        val structure =
            FileStructure(
                entry.path,
                entry.fingerprint,
                listOf(
                    FileBlock(
                        1..6,
                        "run()",
                        listOf(orders.path, mail.path),
                        mapOf(
                            2 to listOf(orders.path),
                            3 to listOf(mail.path),
                            5 to listOf(orders.path, mail.path),
                        ),
                    ),
                ),
            )
        val card = FileViewCard(entry, structure, null, topics, summaries, false)
        val opened = mutableListOf<String>()
        for (zoom in listOf(0.5, 1.0, 1.8)) {
            val panel =
                FileStructurePanel(card, structure, FileStructureActions({ path, _ -> opened += path }, { _, _ -> })).apply {
                    animated = false
                    setSize(1800, 900)
                    zoomTo(zoom)
                }
            val section = panel.sectionBounds(0)!!
            val source = panel.sectionView(0) as SourceTextView
            val rails = panel.railKeys.map { panel.railCardBounds(it)!! }
            assertEquals(2, rails.size)
            assertTrue(rails.all { it.x >= section.x + section.width && it.y == section.y })
            assertFalse(texts(panel).contains("Coordinates the application."))
            assertFalse(texts(panel).contains("Places an order."))
            val idleBounds = panel.sectionBounds(0)

            fun hoverLine(line: Int) = movePointer(panel, panel.linePoint(0, line)!!)
            hoverLine(2)
            assertTrue(texts(panel).contains("Places an order."))
            assertFalse(texts(panel).contains("Sends a message."))
            assertEquals(setOf(2), source.highlightedLines)
            hoverLine(3)
            assertFalse(texts(panel).contains("Places an order."))
            assertTrue(texts(panel).contains("Sends a message."))
            hoverLine(5)
            assertTrue(texts(panel).containsAll(listOf("Places an order.", "Sends a message.")))
            assertEquals(idleBounds, panel.sectionBounds(0))
            hoverLine(4)
            assertNull(panel.shownNote())
            assertEquals(emptySet<Int>(), source.highlightedLines)

            val orderKey = panel.railKeys.single { it.endsWith("Sales > Orders") }
            val orderCard = panel.railCardOnScreen(orderKey)!!
            val onCard = Point2D.Double(orderCard.centerX, orderCard.y + 4)
            movePointer(panel, onCard)
            assertTrue(texts(panel).contains("Places an order."))
            assertFalse(texts(panel).contains("Sends a message."))
            assertEquals(setOf(2, 5), source.highlightedLines)
            descendants(panel).filterIsInstance<ActionLink>().single { it.text == orders.path }.doClick()
            assertEquals(orders.path, opened.last())
            // Leaving the card ends its summary unless a click pinned it; clicking beside the document unpins it.
            leavePointer(panel)
            assertNull(panel.shownNote())
            clickAt(panel, onCard)
            leavePointer(panel)
            assertTrue(texts(panel).contains("Places an order."))
            clickAt(panel, Point2D.Double(panel.width - 2.0, panel.height - 2.0))
            leavePointer(panel)
            assertNull(panel.shownNote())
            assertEquals(emptySet<Int>(), source.highlightedLines)
        }
    }

    @Test
    fun testPendingAndOutsideScopeNeighborsHaveHoverCardsAndLongSummariesFit() {
        val entry = CodeFile("Entry.kt", "/repo/Entry.kt", "work()\n")
        val pending = CodeFile("Pending.kt", "/repo/Pending.kt", "fun work() {}\n")
        val files = listOf(entry, pending)
        val summaries = ReviewSummaries(buildSummaryTree(files))
        val structure =
            FileStructure(
                entry.path,
                entry.fingerprint,
                listOf(
                    FileBlock(
                        1..1,
                        null,
                        listOf(pending.path, "Outside.kt"),
                        mapOf(1 to listOf(pending.path, "Outside.kt")),
                    ),
                ),
            )
        val card = FileViewCard(entry, structure, null, ReviewTopics(files), summaries, true)
        assertEquals(1, card.missingTopics)
        assertEquals(1, card.missingSummaries)
        val panel =
            FileStructurePanel(card, structure, FileStructureActions({ _, _ -> }, { _, _ -> })).apply {
                animated = false
                setSize(1500, 700)
            }
        val source = panel.sectionView(0) as SourceTextView
        assertNull(source.lineAt(0))
        assertNull(source.lineAt(source.height))
        movePointer(panel, panel.linePoint(0, 1)!!)
        assertTrue(texts(panel).containsAll(listOf("Awaiting topic", "No summary yet", "Outside the review scope")))
        val summary = panel.shownNote()!!
        assertTrue(summary.name.startsWith("card-summary:"))
        assertTrue(summary.height >= summary.preferredSize.height)
        leavePointer(panel)
        assertNull(panel.shownNote())
    }

    @Test
    fun testSliceFileLinesMatchesSplitAndJoin() {
        for (text in listOf("", "a", "a\n", "a\nb", "a\nbb\n\nccc\n", "\n\n")) {
            val lines = text.split('\n')
            val starts = fileLineStarts(text)
            assertEquals(lines.size, starts.size)
            for (from in 0..lines.size) {
                for (to in 0..lines.size) {
                    val expected = if (from < to) lines.subList(from, to).joinToString("\n") + "\n" else "\n"
                    assertEquals("'$text' [$from, $to)", expected, sliceFileLines(text, starts, from, to))
                }
            }
        }
    }

    private fun texts(panel: Container) = descendants(panel).filterIsInstance<JTextArea>().map { it.text }
}

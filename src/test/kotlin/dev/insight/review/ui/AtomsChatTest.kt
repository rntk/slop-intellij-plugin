package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ApplicationRule
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ToolCallEvent
import dev.insight.diff.ReviewFile
import dev.insight.review.ReviewTopics
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import dev.insight.review.atoms.AtomChatFocus
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.diffAtoms
import dev.insight.review.wall.WallChatPanel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test
import java.awt.event.FocusEvent
import java.awt.geom.Point2D
import javax.swing.SwingUtilities

class AtomsChatTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    private val patchA = "@@ -1,3 +1,4 @@ fun parse\n a\n-b\n+c\n+d\n e\n@@ -20,2 +21,2 @@ fun close\n-y\n+z\n"
    private val patchB = "@@ -5,1 +5,1 @@ fun write\n-old\n+new\n"
    private val fileA = ReviewFile("src/Parser.kt", "/repo/src/Parser.kt", null, "modified", patchA, "a1")
    private val fileB = ReviewFile("src/Writer.kt", "/repo/src/Writer.kt", null, "modified", patchB, "b1")
    private val files = listOf(fileA, fileB)
    private val units = diffAtoms(files).map { AtomUnit.of(listOf(it)) }
    private val parse = units.first { it.path == fileA.path && it.rows.first == 1 }
    private val summaries =
        AtomSummaries(
            units,
            units.associate { unit ->
                unit.id to
                    Summary(
                        listOf(
                            SummarySegment("Changes ${unit.label}. ", listOf(SummarySource.Rows(unit.rows.first + 1, unit.rows.first + 1))),
                            SummarySegment("It stays compatible.", emptyList()),
                        ),
                    )
            },
        )

    /** A project no chat here asks anything of: chats only start sessions when a chat window opens. */
    private val project =
        java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Project::class.java)) { _, method, _ ->
            if (method.name == "toString") "test project" else null
        } as Project

    private fun withPanel(
        chats: Boolean = true,
        test: (AtomsPanel, MutableList<AtomChatFocus>) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob())
        val store = chatStore(scope)
        val opened = mutableListOf<AtomChatFocus>()
        val port = AtomChatPort(store, { focus -> opened += focus }) { opened.lastOrNull()?.key }
        val panel =
            AtomsPanel(
                AtomsContent(files, summaries, ReviewTopics(files, mapOf(fileA.path to "Core > Parsing", fileB.path to "Core > Output"))),
                AtomsReadingState(),
                AtomsPanelActions(chat = port.takeIf { chats }),
                memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            test(panel, opened)
        } finally {
            panel.dispose()
            Disposer.dispose(store)
            scope.cancel()
        }
    }

    private fun chatStore(scope: CoroutineScope) =
        AtomChats(project, scope) {
            object : ChatBackend {
                override suspend fun reply(
                    messages: List<ChatMessage>,
                    onToolCall: suspend (ToolCallEvent) -> Unit,
                ) = "ok"
            }
        }

    private fun buttons(panel: AtomsPanel) = allDescendants(panel).filterIsInstance<AtomChatButton>()

    private fun rowPoint(
        panel: AtomsPanel,
        unit: AtomUnit,
        segment: Int?,
    ): Point2D {
        val index = (0 until panel.sectionCount).first { panel.sectionPath(it) == unit.path }
        val wall = panel.wall(unit.path)!!
        val block = wall.blocks.first { it.entry.unit.id == unit.id }
        val y = segment?.let { s -> block.items.first { it.segment == s }.let { (it.top + it.bottom) / 2.0 } } ?: (block.top + 2.0)
        val section = panel.sectionBounds(index)!!
        return panel.screenOf(Point2D.Double(section.x + 1 + wall.textLeft + 4.0, panel.sectionBodyTop(index)!! + y))
    }

    @Test
    fun `without chats the page has no chat buttons or links`() =
        withPanel(chats = false) { panel, _ ->
            assertTrue(buttons(panel).isEmpty())
            assertFalse("Chat" in linkLabels(panel))
        }

    @Test
    fun `every atom heading and sentence has a chat button that shows only on hover until it has a chat`() =
        withPanel { panel, _ ->
            val strip = buttons(panel).filter { it.name.orEmpty().startsWith("atoms-chat:${fileA.path}#") }
            // Two atoms in file A, each with a heading and two sentences.
            assertEquals(6, strip.size)
            assertTrue(strip.none { it.shown })
            movePointer(panel, rowPoint(panel, parse, 1))
            val shown = strip.filter { it.shown }
            assertEquals(listOf("atoms-chat:${fileA.path}#${parse.id}.1"), shown.map { it.name })
            assertEquals("Ask the AI about this sentence of ${unitTitle(parse)}", shown.single().getToolTipText(null))
        }

    @Test
    fun `a sentence's chat button opens a chat about that sentence and shows its snippet`() =
        withPanel { panel, opened ->
            val button = buttons(panel).single { it.name == "atoms-chat:${fileA.path}#${parse.id}.0" }
            button.doClick()
            val focus = opened.single() as AtomChatFocus.Sentence
            assertEquals(parse, focus.unit)
            assertEquals(0, focus.segment)
            assertEquals("Changes ${parse.label}.", focus.sentence)
            assertEquals(listOf(2..2), focus.cited)
            assertNotNull(panel.shownNote())
            // The open chat keeps its button shown and marked.
            assertTrue(button.shown)
        }

    @Test
    fun `keyboard focus keeps a visible chat button in place and reveals a hidden one`() =
        withPanel { panel, _ ->
            val button = buttons(panel).single { it.name == "atoms-chat:${fileA.path}#${parse.id}.0" }
            val focus = FocusEvent(button, FocusEvent.FOCUS_GAINED, false, null, FocusEvent.Cause.TRAVERSAL_FORWARD)
            val area = SwingUtilities.convertRectangle(button.parent, button.bounds, panel)
            assertTrue(panel.bounds.contains(area))
            val initial = panel.camera
            button.focusListeners.forEach { it.focusGained(focus) }
            assertEquals(initial, panel.camera)
            assertFalse(panel.hasReturnPoint)

            panel.setSize(panel.width, area.y)
            panel.doLayout()
            button.focusListeners.forEach { it.focusGained(focus) }
            assertTrue(panel.camera != initial)
        }

    @Test
    fun `inactive chat windows are released unless they hold drafts and conversations survive reopening`() {
        val scope = CoroutineScope(SupervisorJob())
        val store = chatStore(scope)
        val dock = AtomChatDock(store, onClose = {}, reveal = {})
        val first = AtomChatFocus.File(fileA.path, emptyList(), null)
        val second = AtomChatFocus.File(fileB.path, emptyList(), null)

        fun shownWindow() = dock.components.filterIsInstance<WallChatPanel>().single()

        try {
            dock.show(first)
            val draftWindow = shownWindow()
            val firstConversation = store.chats.active(first.key)
            draftWindow.input.text = "Unsent question"
            dock.show(second)
            val emptyWindow = shownWindow()
            val secondConversation = store.chats.active(second.key)

            dock.show(first)
            assertSame(draftWindow, shownWindow())
            assertEquals("Unsent question", shownWindow().input.text)
            assertSame(firstConversation, store.chats.active(first.key))

            dock.show(second)
            assertNotSame(emptyWindow, shownWindow())
            assertSame(secondConversation, store.chats.active(second.key))
        } finally {
            Disposer.dispose(dock)
            Disposer.dispose(store)
            scope.cancel()
        }
    }

    @Test
    fun `an atom heading's chat button opens a chat about the whole atom`() =
        withPanel { panel, opened ->
            buttons(panel).single { it.name == "atoms-chat:${fileA.path}#${parse.id}.unit" }.doClick()
            val focus = opened.single() as AtomChatFocus.Block
            assertEquals(parse, focus.unit)
            assertEquals("Hunk", focus.levelLabel)
        }

    @Test
    fun `file headers and rail cards open chats about their file and topic`() =
        withPanel { panel, opened ->
            paintOnce(panel)
            val areas = panel.linkAreas().filter { it.first == "Chat" }.map { it.second }
            assertTrue(areas.size >= 2)
            for (area in areas) {
                clickAt(panel, Point2D.Double(area.centerX, area.centerY))
                paintOnce(panel)
            }
            val levels = opened.map { it::class }.toSet()
            assertTrue(AtomChatFocus.File::class in levels)
            assertTrue(AtomChatFocus.Topic::class in levels)
            val topic = opened.filterIsInstance<AtomChatFocus.Topic>().first()
            assertTrue(topic.files.isNotEmpty())
            assertTrue(topic.files.all { it in topic.entries })
        }

    @Test
    fun `the preview card of a sentence has a chat button`() =
        withPanel { panel, opened ->
            buttons(panel).single { it.name == "atoms-chat:${fileA.path}#${parse.id}.0" }.doClick()
            opened.clear()
            val cardButton = allDescendants(panel.shownNote()!!).filterIsInstance<AtomChatButton>().single()
            cardButton.doClick()
            assertTrue(opened.single() is AtomChatFocus.Sentence)
        }

    @Test
    fun `the review chat covers every file the page shows`() =
        withPanel { panel, _ ->
            val focus = panel.reviewChatFocus()
            assertEquals(files.map { it.path }.toSet(), focus.files.toSet())
            assertEquals(2, focus.entries.getValue(fileA.path).size)
        }
}

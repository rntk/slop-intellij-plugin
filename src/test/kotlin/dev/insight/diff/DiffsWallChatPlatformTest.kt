package dev.insight.diff

import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBTextArea
import dev.insight.agent.ChatRole
import dev.insight.chat.ChatTranscriptPanel
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmRole
import dev.insight.review.CanvasTabKey
import dev.insight.review.ui.LinkedTextPane
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.chooseView
import dev.insight.review.wall.WallChatPanel
import dev.insight.review.wall.WallView
import dev.insight.review.wall.resetSavedWallModes
import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JScrollPane
import javax.swing.SwingUtilities

/** A Diffs wall block's Chat tab unfolds independent chats about that file, which outlast folding and the wall's scopes. */
@Suppress("ktlint:standard:function-naming")
class DiffsWallChatPlatformTest : BasePlatformTestCase() {
    override fun tearDown() {
        try {
            resetSavedWallModes()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private fun file(path: String) =
        ReviewFile(
            path,
            "/project/$path",
            null,
            "modified",
            "@@ -1 +1 @@\n-old\n+new $path\n",
            path,
            before = "old\n",
            after = "new $path\n",
        )

    private fun descendants(container: Container): List<Component> =
        (
            if (container is NoteCanvas) {
                container.pageKeys.map(container::editorPage)
            } else {
                container.components.toList()
            }
        ).flatMap {
            listOf(it) + if (it is Container) descendants(it) else emptyList()
        }

    private fun click(component: JComponent) {
        component.dispatchEvent(
            MouseEvent(
                component,
                MouseEvent.MOUSE_PRESSED,
                0L,
                InputEvent.BUTTON1_DOWN_MASK,
                2,
                2,
                1,
                false,
                MouseEvent.BUTTON1,
            ),
        )
        component.dispatchEvent(
            MouseEvent(
                component,
                MouseEvent.MOUSE_RELEASED,
                1L,
                0,
                2,
                2,
                1,
                false,
                MouseEvent.BUTTON1,
            ),
        )
    }

    fun testWallHeaderStaysInReachAfterScrolling() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {}, complete = { Completion("Reply.") })
        try {
            val files = (1..40).map { file("src/File$it.kt") }
            tab.update(ReviewSnapshot(files, emptyList()))
            chooseView(tab, "Diffs wall")
            val host = tab.canvas.editorPage(CanvasTabKey.Wall)
            val links = descendants(host).filterIsInstance<ActionLink>()
            val mode = links.single { it.name == "diffs-wall-mode" }
            val chat = links.single { it.name == "diffs-wall-canvas-chat-link" }
            mode.doClick()
            assertEquals("Cards", mode.text)
            host.setSize(800, 400)

            fun layout(container: Container) {
                container.doLayout()
                container.components.filterIsInstance<Container>().forEach(::layout)
            }
            layout(host)
            val pane = descendants(host).filterIsInstance<JScrollPane>().single()
            val viewport = pane.viewport

            fun position(link: ActionLink) = SwingUtilities.convertPoint(link, 0, 0, host)
            val modeAtTop = position(mode)
            val chatAtTop = position(chat)
            val distance = viewport.view.height - viewport.height
            assertTrue(distance > viewport.height)
            viewport.viewPosition = Point(0, distance)
            assertEquals(distance, viewport.viewPosition.y)
            assertEquals(modeAtTop, position(mode))
            assertEquals(chatAtTop, position(chat))
            for (link in listOf(mode, chat)) {
                val bounds = SwingUtilities.convertRectangle(link.parent, link.bounds, host)
                assertTrue(Rectangle(0, 0, host.width, host.height).contains(bounds))
            }
            // The skim column's stuck file headers stack below the page header rather than under it.
            // A header the next file pushes up is clipped at the viewport's top, which sits below the page header.
            val headerBottom = SwingUtilities.convertPoint(mode.parent, 0, mode.parent.height, host).y
            val viewportTop = SwingUtilities.convertPoint(viewport, 0, 0, host).y
            assertTrue(viewportTop >= headerBottom)
            val stuck =
                descendants(host)
                    .filterIsInstance<WallView.BlockView>()
                    .filter { !it.visibleRect.isEmpty && it.stickyTop > 0 && it.stickyTop == it.visibleRect.y }
            for (block in stuck) {
                assertEquals(viewportTop, SwingUtilities.convertPoint(block, 0, block.stickyTop, host).y)
            }

            chat.doClick()
            assertEquals(distance, viewport.viewPosition.y)
            assertTrue(descendants(host).any { it is WallChatPanel })
            mode.doClick()
            assertEquals("Skim", mode.text)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test long provider labels leave room for the chat controls`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {}, complete = { Completion("Reply.") })
        try {
            tab.update(ReviewSnapshot(listOf(file("src/a.kt")), emptyList()))
            chooseView(tab, "Diffs wall")
            descendants(tab.canvas).filterIsInstance<ActionLink>().single { it.name == "diffs-wall-canvas-chat-link" }.doClick()
            val panel = descendants(tab.canvas).filterIsInstance<WallChatPanel>().single()
            val provider = descendants(panel).filterIsInstance<ActionLink>().single { it.name == "diffs-wall-chat-provider" }
            assertTrue(provider.toolTipText.contains(provider.text))
            provider.text = "OpenAI-compatible provider · " + "very-long-model-name-".repeat(20)
            val history = descendants(panel).filterIsInstance<ComboBox<*>>().single()
            val buttons = descendants(panel).filterIsInstance<JButton>()

            fun layoutTree(container: Container) {
                container.doLayout()
                container.components.filterIsInstance<Container>().forEach(::layoutTree)
            }
            for (width in listOf(400, 320)) {
                panel.setSize(width, 400)
                layoutTree(panel)
                val providerBounds = SwingUtilities.convertRectangle(provider.parent, provider.bounds, panel)
                assertTrue(provider.width > 0)
                assertTrue(provider.width < provider.preferredSize.width)
                for (button in buttons.filter { it.text == "Send" || it.text == "Stop" }) {
                    val bounds = SwingUtilities.convertRectangle(button.parent, button.bounds, panel)
                    assertFalse(providerBounds.intersects(bounds))
                    assertTrue(bounds.x >= 0 && bounds.x + bounds.width <= panel.width)
                    assertEquals(button.preferredSize.width, button.width)
                }
                val historyBounds = SwingUtilities.convertRectangle(history.parent, history.bounds, panel)
                for (name in listOf("new", "delete", "hide")) {
                    val button = buttons.single { it.name == "diffs-wall-$name-chat" }
                    val bounds = SwingUtilities.convertRectangle(button.parent, button.bounds, panel)
                    assertTrue(button.icon != null)
                    assertTrue(button.text.isNullOrEmpty())
                    assertFalse(historyBounds.intersects(bounds))
                    assertEquals(historyBounds.y + historyBounds.height / 2, bounds.y + bounds.height / 2)
                }
            }
            buttons.single { it.name == "diffs-wall-hide-chat" }.doClick()
            assertTrue(descendants(tab.canvas).filterIsInstance<WallChatPanel>().isEmpty())
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test a block's chat tab unfolds independent chats about its file`() {
        val requests = CopyOnWriteArrayList<CompletionRequest>()
        val tab =
            DiffReviewWorkspace(project, { emptyList() }, {}, complete = {
                requests += it
                Completion("Reply ${requests.size}.")
            })
        try {
            val files = listOf(file("src/a.kt"), file("src/b.kt"))
            tab.update(ReviewSnapshot(files, emptyList()))
            chooseView(tab, "Diffs wall")
            val block = descendants(tab.canvas).filterIsInstance<WallView.BlockView>().first()
            val surface = block.parent as JComponent
            surface.doLayout()

            fun chatTabs() = descendants(tab.canvas).filterIsInstance<WallView.ChatTab>()

            fun panels() = descendants(tab.canvas).filterIsInstance<WallChatPanel>()
            assertEquals(files.map { "diffs-wall-chat-tab:${it.path}" }, chatTabs().map { it.name })
            val chatTab = chatTabs().first()
            // The tab hangs off the block's right edge, inside the gap before the next column.
            assertEquals(block.x + block.width - 1, chatTab.x)
            assertTrue(chatTab.y >= block.y && chatTab.y + chatTab.height <= block.y + block.height)
            assertTrue(panels().isEmpty())

            assertTrue(chatTab.isFocusable)
            assertEquals("Chat about src/a.kt", chatTab.accessibleContext.accessibleName)
            assertTrue(chatTab.accessibleContext.accessibleAction.doAccessibleAction(0))
            assertTrue(chatTab.isSelected)
            val panel = panels().single()
            assertEquals("diffs-wall-chat:src/a.kt", panel.name)
            surface.doLayout()
            assertEquals(chatTab.x + chatTab.width, panel.x)
            assertEquals(block.y, panel.y)
            // The window is in front of the blocks it reaches over.
            assertSame(panel, surface.getComponent(0))

            panel.send("Why is it new?")
            PlatformTestUtil.waitWithEventsDispatching(
                "The reply should finish",
                { requests.size == 1 && !panelBusy(panel) },
                10, // seconds
            )
            val request = requests.single()
            val system = request.messages.first { it.role == LlmRole.SYSTEM }.content
            // The block's own diff is pinned; other files are left to the tools.
            assertTrue(system.contains("path: src/a.kt"))
            assertTrue(system.contains("+new src/a.kt"))
            assertFalse(system.contains("+new src/b.kt"))
            val tools = request.tools.map { it.name }.toSet()
            assertTrue(tools.containsAll(setOf("search_diff", "read_diff_files", "read_diff_source", "read_file", "search_text")))
            assertFalse("add_diff_notes" in tools)
            assertTrue(texts(panel).contains("Reply 1."))
            // The review's own chat is a separate conversation.
            assertTrue(tab.session.messages.none { it.role == ChatRole.USER })

            val history = descendants(panel).filterIsInstance<ComboBox<*>>().single()
            val newChat = descendants(panel).filterIsInstance<JButton>().single { it.name == "diffs-wall-new-chat" }
            newChat.doClick()
            assertEquals(2, history.itemCount)
            assertEquals(1, history.selectedIndex)
            assertFalse(texts(panel).contains("Reply 1."))
            // A new chat that is still empty is reused rather than piling up.
            newChat.doClick()
            assertEquals(2, history.itemCount)
            history.selectedIndex = 0
            assertTrue(texts(panel).contains("Reply 1."))

            // Folding keeps the chats; another scope's block for the same file unfolds them again.
            click(chatTab)
            assertFalse(chatTab.isSelected)
            assertTrue(panels().isEmpty())
            tab.openDiffsWall(listOf(files[0]), "Subset")
            assertTrue(panels().isEmpty())
            chatTabs().single().doClick()
            val reopened = panels().single()
            assertEquals(2, descendants(reopened).filterIsInstance<ComboBox<*>>().single().itemCount)
            assertTrue(texts(reopened).contains("Reply 1."))
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test the wall's own chat has every diff on the wall in its context`() {
        val requests = CopyOnWriteArrayList<CompletionRequest>()
        val tab =
            DiffReviewWorkspace(project, { emptyList() }, {}, complete = {
                requests += it
                Completion("Reply ${requests.size}.")
            })
        try {
            val files = listOf(file("src/a.kt"), file("src/b.kt"), file("src/c.kt"))
            tab.update(ReviewSnapshot(files, emptyList()))
            chooseView(tab, "Diffs wall")

            fun link() = descendants(tab.canvas).filterIsInstance<ActionLink>().single { it.name == "diffs-wall-canvas-chat-link" }

            fun panels() = descendants(tab.canvas).filterIsInstance<WallChatPanel>()
            assertEquals("Chat about these changes", link().text)
            assertTrue(link().isVisible)
            assertTrue(panels().isEmpty())

            link().doClick()
            val panel = panels().single()
            assertEquals("diffs-wall-canvas-chat", panel.name)
            val surface = panel.parent as JComponent
            surface.doLayout()
            assertSame(panel, surface.getComponent(0))
            assertTrue(panel.width > 0 && panel.height > 0)
            assertEquals("Hide chat", link().text)

            panel.send("How do these changes relate?")
            PlatformTestUtil.waitWithEventsDispatching(
                "The reply should finish",
                { requests.size == 1 && !panelBusy(panel) },
                10, // seconds
            )
            val system =
                requests
                    .single()
                    .messages
                    .first { it.role == LlmRole.SYSTEM }
                    .content
            files.forEach { assertTrue(system.contains("+new ${it.path}")) }
            assertTrue("search_diff" in requests.single().tools.map { it.name })
            assertTrue(texts(panel).contains("Reply 1."))
            // The file chats and the review's own chat are separate conversations.
            assertTrue(tab.session.messages.none { it.role == ChatRole.USER })

            // A subset of the change stays in the same chat, whose next question carries only the wall's diffs.
            tab.openDiffsWall(listOf(files[1]), "Subset")
            assertSame(panel, panels().single())
            panel.send("And now?")
            PlatformTestUtil.waitWithEventsDispatching(
                "The reply should finish",
                { requests.size == 2 && !panelBusy(panel) },
                10, // seconds
            )
            val subset = requests[1].messages.first { it.role == LlmRole.SYSTEM }.content
            assertTrue(subset.contains("+new src/b.kt"))
            assertFalse(subset.contains("+new src/a.kt"))

            link().doClick()
            assertTrue(panels().isEmpty())
            link().doClick()
            assertSame(panel, panels().single())
            assertTrue(texts(panel).contains("Reply 2."))
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test wide code block in wall chat enables horizontal scrolling without clipping`() {
        val wideCode = "val extremelyLongIdentifierThatMustNotBeClippedInWallChatPanel = computeValue(alpha, beta, gamma, delta)"
        val tab = DiffReviewWorkspace(project, { emptyList() }, {}, complete = { Completion("```kotlin\n$wideCode\n```") })
        try {
            tab.update(ReviewSnapshot(listOf(file("src/a.kt")), emptyList()))
            chooseView(tab, "Diffs wall")
            descendants(tab.canvas).filterIsInstance<ActionLink>().single { it.name == "diffs-wall-canvas-chat-link" }.doClick()
            val panel = descendants(tab.canvas).filterIsInstance<WallChatPanel>().single()
            panel.setSize(400, 400)

            fun layoutTree(container: Container) {
                container.doLayout()
                container.components.filterIsInstance<Container>().forEach(::layoutTree)
            }
            layoutTree(panel)

            panel.send("Show code")
            PlatformTestUtil.waitWithEventsDispatching("Reply should finish", { !panelBusy(panel) }, 10)
            val panes = descendants(panel).filterIsInstance<LinkedTextPane>()
            assertTrue(panes.isNotEmpty())
            PlatformTestUtil.waitWithEventsDispatching("Markdown should render", {
                panes.any { it.document.getText(0, it.document.length).contains(wideCode) }
            }, 5)
            layoutTree(panel)

            val transcript = descendants(panel).filterIsInstance<ChatTranscriptPanel>().single()
            val scrollPane = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, transcript) as JScrollPane
            assertFalse("Wide code block should allow horizontal scrolling", transcript.scrollableTracksViewportWidth)
            assertTrue(
                "Transcript width (${transcript.width}) should exceed viewport (${scrollPane.viewport.width})",
                transcript.width > scrollPane.viewport.width,
            )
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test wall chat window can be resized by dragging edge and reset on double click`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {}, complete = { Completion("Reply.") })
        try {
            tab.update(ReviewSnapshot(listOf(file("src/a.kt")), emptyList()))
            chooseView(tab, "Diffs wall")
            val host = tab.canvas.editorPage(CanvasTabKey.Wall)
            host.setSize(900, 600)

            fun layoutTree(container: Container) {
                container.doLayout()
                container.components.filterIsInstance<Container>().forEach(::layoutTree)
            }
            layoutTree(host)
            descendants(host).filterIsInstance<ActionLink>().single { it.name == "diffs-wall-canvas-chat-link" }.doClick()
            val panel = descendants(host).filterIsInstance<WallChatPanel>().single()
            layoutTree(host)

            val initialWidth = panel.width
            assertTrue(initialWidth > 0)
            val x = 2
            val y = panel.height / 2
            panel.dispatchEvent(
                MouseEvent(panel, MouseEvent.MOUSE_PRESSED, 1L, InputEvent.BUTTON1_DOWN_MASK, x, y, 500, 300, 1, false, MouseEvent.BUTTON1),
            )
            panel.dispatchEvent(
                MouseEvent(
                    panel,
                    MouseEvent.MOUSE_DRAGGED,
                    2L,
                    InputEvent.BUTTON1_DOWN_MASK,
                    x - 100,
                    y,
                    400,
                    300,
                    1,
                    false,
                    MouseEvent.BUTTON1,
                ),
            )
            panel.dispatchEvent(MouseEvent(panel, MouseEvent.MOUSE_RELEASED, 3L, 0, x - 100, y, 400, 300, 1, false, MouseEvent.BUTTON1))
            layoutTree(host)
            assertEquals(initialWidth + 100, panel.width)

            panel.dispatchEvent(MouseEvent(panel, MouseEvent.MOUSE_CLICKED, 4L, 0, x, y, 500, 300, 2, false, MouseEvent.BUTTON1))
            layoutTree(host)
            assertEquals(initialWidth, panel.width)
        } finally {
            Disposer.dispose(tab)
        }
    }

    private fun texts(panel: WallChatPanel) =
        descendants(panel).filterIsInstance<LinkedTextPane>().map { it.markdown } +
            descendants(panel).filterIsInstance<JBTextArea>().filter { !it.isEditable }.map { it.text }

    private fun panelBusy(panel: WallChatPanel) =
        descendants(panel).filterIsInstance<javax.swing.JButton>().single { it.text == "Stop" }.isEnabled
}

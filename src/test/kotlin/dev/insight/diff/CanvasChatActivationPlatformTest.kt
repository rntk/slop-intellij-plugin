package dev.insight.diff

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.replaceService
import com.intellij.toolWindow.ToolWindowHeadlessManagerImpl
import dev.insight.codereview.CodeReviewPanel
import dev.insight.review.ChatFocus
import dev.insight.review.chatFocusTitle
import dev.insight.review.ui.ReviewHost
import dev.insight.review.ui.ReviewWorkspace
import java.awt.Container
import javax.swing.JPanel
import javax.swing.JRootPane

class CanvasChatActivationPlatformTest : FileEditorManagerTestCase() {
    fun testDiffChatPreservesCanvasWhenWindowShowsImmediately() = checkActivation(DiffReviewPanel(project), "Code Review", false)

    fun testDiffChatPreservesCanvasWhenWindowShowsLater() = checkActivation(DiffReviewPanel(project), "Code Review", true)

    fun testCodeChatPreservesCanvasWhenWindowShowsImmediately() = checkActivation(CodeReviewPanel(project), "Code Review", false)

    fun testCodeChatPreservesCanvasWhenWindowShowsLater() = checkActivation(CodeReviewPanel(project), "Code Review", true)

    private fun checkActivation(
        panel: JPanel,
        id: String,
        deferred: Boolean,
    ) {
        JRootPane().contentPane.add(panel)
        val disposable = Disposer.newDisposable()
        var activation: Runnable? = null
        var hidden = 0
        val window =
            object : ToolWindowHeadlessManagerImpl.MockToolWindow(project) {
                override fun getId() = id

                override fun activate(
                    runnable: Runnable?,
                    autoFocusContents: Boolean,
                    forced: Boolean,
                ) {
                    val show =
                        Runnable {
                            project.messageBus.syncPublisher(ToolWindowManagerListener.TOPIC).toolWindowShown(this)
                            runnable?.run()
                        }
                    if (deferred) activation = show else show.run()
                }

                override fun hide() {
                    hidden++
                }

                override fun hide(runnable: Runnable?) {
                    hidden++
                }
            }
        project.replaceService(
            ToolWindowManager::class.java,
            object : ToolWindowHeadlessManagerImpl(project) {
                override fun getToolWindow(toolWindowId: String?) = if (toolWindowId == id) window else super.getToolWindow(toolWindowId)
            },
            disposable,
        )
        val manager = FileEditorManager.getInstance(project)

        fun canvas(review: ReviewWorkspace<*, *>) = review.canvasFile
        try {
            val (hub, start) =
                when (panel) {
                    is DiffReviewPanel -> panel.hub to panel.start
                    is CodeReviewPanel -> panel.hub to panel.start
                    else -> error("Unexpected review panel")
                }
            val review = (panel as? DiffReviewPanel)?.review ?: (panel as CodeReviewPanel).review
            val original = canvas(review)
            assertTrue("The Start page opens first", manager.isFileOpen(start.file))
            assertFalse(manager.isFileOpen(hub.file))
            assertFalse("The views open from their tiles", manager.isFileOpen(original))
            start.continueButton.doClick()
            assertTrue("Start opens the hub", manager.isFileOpen(hub.file))
            assertFalse("Start closes the Start page", manager.isFileOpen(start.file))
            val host =
                panel.javaClass
                    .getDeclaredField("host")
                    .apply { isAccessible = true }
                    .get(panel) as ReviewHost<*>
            // Code Review opens the hub on the listing; a view loads the files.
            review.sourceLoader?.start()
            PlatformTestUtil.waitWithEventsDispatching("The review should load", { !review.state.refreshing }, 10)
            host.openCanvas(true)
            assertTrue(manager.isFileOpen(original))
            host.openChat(ChatFocus("a.kt", listOf("a.kt")))
            assertEquals("Chat: a.kt", review.focus?.let { chatFocusTitle(it) })
            if (deferred) {
                assertNotNull("Tool window activation must be pending", activation)
                activation!!.run()
                activation = null
            }
            assertTrue("Showing the window for To Chat must preserve the canvas", manager.isFileOpen(original))
            assertEquals("Showing the window for To Chat keeps it open", 0, hidden)
            manager.closeFile(start.file)
            project.messageBus.syncPublisher(ToolWindowManagerListener.TOPIC).toolWindowShown(window)
            assertTrue("A later ordinary window show must open the Start page", manager.isFileOpen(start.file))
            assertEquals("An ordinary window show hides the side panel again", 1, hidden)

            // The Open chat tile shows the chat in the window, which stays open.
            review.tileGrid.click("chat")
            if (deferred) {
                assertNotNull("Tool window activation must be pending", activation)
                activation!!.run()
            }
            assertEquals("Opening the chat keeps the window open", 1, hidden)
            assertTrue(descendants(panel).any { it === review.chat })
        } finally {
            Disposer.dispose(panel as com.intellij.openapi.Disposable)
            Disposer.dispose(disposable)
            Disposer.dispose(window.disposable)
        }
    }

    private fun descendants(container: Container): List<java.awt.Component> =
        container.components.flatMap {
            listOf(it) + if (it is Container) descendants(it) else emptyList()
        }
}

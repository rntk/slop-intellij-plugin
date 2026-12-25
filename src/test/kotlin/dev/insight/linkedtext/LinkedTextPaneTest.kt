package dev.insight.linkedtext

import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.review.ui.addTestPeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.awt.Point
import javax.swing.JMenuItem

@Suppress("ktlint:standard:function-naming")
class LinkedTextPaneTest : BasePlatformTestCase() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun tearDown() {
        try {
            scope.cancel()
        } finally {
            super.tearDown()
        }
    }

    private fun pane(markdown: String): LinkedTextPane {
        myFixture.addFileToProject("src/A.kt", "fun a() = 1\n")
        return LinkedTextPane(project, scope).apply {
            setSize(400, 100)
            this.markdown = markdown
            addTestPeer(this, testRootDisposable)
            PlatformTestUtil.waitWithEventsDispatching("links should resolve", { renderedLinks.isNotEmpty() }, 10)
        }
    }

    fun `test rendering finishes when the markdown exceeds the cache budget`() {
        val pane = LinkedTextPane(project, scope)
        // The source exceeds the cache budget, but the renderer truncates it at the first line.
        pane.markdown = "# Large reply\n" + " ".repeat(8 * 1024 * 1024)

        PlatformTestUtil.waitWithEventsDispatching("oversized markdown should finish rendering", {
            scope.coroutineContext[Job]!!.children.none()
        }, 10)
        assertTrue(pane.document.getText(0, pane.document.length).contains("Large reply"))
    }

    fun `test text without a selection or link has no menu so the host's applies`() {
        val pane = pane("Plain words then `src/A.kt:1`")
        pane.caretPosition = 0
        assertFalse(pane.hasContextMenu(Point(399, 99)))
        assertNull(pane.contextMenu(Point(399, 99)))
    }

    fun `test a selection offers Context first, then Copy`() {
        val pane = pane("Plain words then `src/A.kt:1`")
        pane.selectAll()
        val menu = pane.contextMenu(Point(399, 99))!!
        val items = menu.components.filterIsInstance<JMenuItem>()
        assertEquals("Context…", items.first().text)
        assertEquals("linked-text-action:SelectionContext", items.first().name)
        assertEquals("Copy", items.last().text)
    }

    fun `test a link at the caret has a menu for the keyboard`() {
        val pane = pane("`src/A.kt:1` first")
        pane.caretPosition = pane.document.getText(0, pane.document.length).indexOf("src")
        val items = pane.contextMenu(null)!!.components.filterIsInstance<JMenuItem>()
        assertEquals("text-link-action:Context", items.first().name)
    }

    fun `test off-screen cached and cachedPlain trigger idle release without listeners`() {
        myFixture.addFileToProject("src/A.kt", "fun a() = 1\n")
        val links = project.service<LinkedTextLinks>()
        val previousDelay = links.idleReleaseMs
        try {
            links.idleReleaseMs = 150L
            assertNull(links.cached("See `src/A.kt:1`"))
            assertNull(links.cachedPlain("See src/A.kt:1"))
            PlatformTestUtil.waitWithEventsDispatching("links should load snapshot", { links.hasLoadedData }, 10)
            PlatformTestUtil.waitWithEventsDispatching("links should release idle data", { !links.hasLoadedData }, 10)
        } finally {
            links.idleReleaseMs = previousDelay
        }
    }
}

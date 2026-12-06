package dev.insight.diff

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.review.ui.ReviewTabsController

/** An edit to a reviewed file blocks stale-data actions at once, while stopping and redrawing tabs waits for the callback to end. */
@Suppress("ktlint:standard:function-naming")
class DiffReviewStaleEditTest : BasePlatformTestCase() {
    fun `test an edit marks tabs stale in the callback and invalidates them after it`() {
        val panel = DiffReviewPanel(project)
        try {
            val state = field<DiffReviewState>(panel, "state")
            PlatformTestUtil.waitWithEventsDispatching("Local changes should load", { !state.refreshing }, 10)
            val reviewed = myFixture.addFileToProject("src/a.kt", "old\n").virtualFile
            val other = myFixture.addFileToProject("src/b.kt", "other\n").virtualFile
            state.update(ReviewSnapshot(listOf(ReviewFile("src/a.kt", reviewed.path, null, "modified", "-x\n+old\n", "1")), emptyList()))
            val tab = field<ReviewTabsController<DiffReviewTab>>(panel, "tabs").live.first()
            tab.update(state.snapshot)
            assertFalse(tab.state.refreshing)

            edit(other)
            assertFalse("An unrelated edit leaves the tab usable", tab.state.refreshing)

            edit(reviewed)
            assertTrue("The edit disables stale-data actions within the callback", tab.state.refreshing)
            assertTrue(state.refreshing)
            assertEquals(setOf(reviewed.path), field<Set<String>>(panel, "stalePaths"))
            assertTrue("Stopping and redrawing the tabs is deferred", field<Boolean>(panel, "staleFlushQueued"))

            edit(reviewed)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue("A burst of edits invalidates the tabs once, after the callback", field<Set<String>>(panel, "stalePaths").isEmpty())
            assertFalse(field<Boolean>(panel, "staleFlushQueued"))
            assertTrue(tab.state.refreshing)
        } finally {
            Disposer.dispose(panel)
        }
    }

    private fun edit(file: com.intellij.openapi.vfs.VirtualFile) {
        val document = FileDocumentManager.getInstance().getDocument(file)!!
        WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "x") }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(
        owner: Any,
        name: String,
    ): T =
        owner.javaClass
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(owner) as T
}

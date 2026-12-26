package dev.insight.diff

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.model.ReviewFile

/** An edit to a reviewed file blocks stale-data actions at once, while stopping and redrawing the review waits for the callback to end. */
@Suppress("ktlint:standard:function-naming")
class DiffReviewStaleEditTest : BasePlatformTestCase() {
    fun `test an edit marks the review stale in the callback and invalidates it after it`() {
        val panel = DiffReviewPanel(project)
        try {
            val state = panel.review.state
            val reloader = field<DiffReviewReloader>(panel, "reloader")
            PlatformTestUtil.waitWithEventsDispatching("Local changes should load", { !state.refreshing }, 10)
            val reviewed = myFixture.addFileToProject("src/a.kt", "old\n").virtualFile
            val other = myFixture.addFileToProject("src/b.kt", "other\n").virtualFile
            state.update(ReviewSnapshot(listOf(ReviewFile("src/a.kt", reviewed.path, null, "modified", "-x\n+old\n", "1")), emptyList()))
            assertFalse(state.refreshing)

            edit(other)
            assertFalse("An unrelated edit leaves the review usable", state.refreshing)

            edit(reviewed)
            assertTrue("The edit disables stale-data actions within the callback", state.refreshing)
            assertEquals(setOf(reviewed.path), field<Set<String>>(reloader, "stalePaths"))
            assertTrue("Stopping and redrawing the review is deferred", field<Boolean>(reloader, "staleFlushQueued"))

            edit(reviewed)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue(
                "A burst of edits invalidates the review once, after the callback",
                field<Set<String>>(reloader, "stalePaths").isEmpty(),
            )
            assertFalse(field<Boolean>(reloader, "staleFlushQueued"))
            assertTrue(state.refreshing)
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

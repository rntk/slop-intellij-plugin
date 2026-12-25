package dev.insight.review.wall

import com.intellij.openapi.application.EDT
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.diff.DiffsWallContent
import dev.insight.diff.DiffsWallView
import dev.insight.model.ReviewFile
import dev.insight.review.FileSummaries
import dev.insight.review.WallScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Which file chat windows a Diffs wall keeps as files fold, scopes change and files leave. */
@Suppress("ktlint:standard:function-naming")
class WallChatsPlatformTest : BasePlatformTestCase() {
    private val files =
        listOf("a", "b", "c").map {
            ReviewFile(
                "src/$it.kt",
                "/src/$it.kt",
                null,
                "modified",
                "@@ -1 +1 @@\n-old\n+new\n",
                it,
                before = "old\n",
                after = "new\n",
            )
        }

    private fun withWall(test: (DiffsWallView) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        val chats = silentWallChats(project, scope)
        val wall =
            DiffsWallView(
                openDiff = { _, _ -> },
                showAllChanges = {},
                chats = chats,
                project = project,
                scope = scope,
                allFiles = { files },
            )
        try {
            test(wall)
        } finally {
            Disposer.dispose(wall)
            Disposer.dispose(chats)
            scope.cancel()
        }
    }

    fun `test folded file chats are released unless they hold unsent text`() =
        withWall { wall ->
            wall.show(DiffsWallContent(WallScope(null, "All changes"), files, FileSummaries(emptyMap())))
            val view = wall.view
            val (a, b, c) = files.map { it.path }

            view.toggleChat(a)
            view.toggleChat(b)
            val drafted = view.chatWindow(b)!!
            drafted.input.text = "Unsent question"
            view.toggleChat(a)
            view.toggleChat(b)
            assertNull("A folded window without unsent text is released", view.chatWindow(a))
            view.toggleChat(c)
            assertTrue("A folded window with unsent text is kept", view.chatWindow(b) === drafted)
            view.toggleChat(a)
            assertTrue("Unfolded windows stay", view.chatShown(c) && view.chatWindow(c) != null && view.chatWindow(a) != null)
        }

    fun `test scope change and file removal release inactive chat panels unless drafted`() =
        withWall { wall ->
            val (aFile, bFile, cFile) = files
            val (a, b, c) = files.map { it.path }
            wall.show(DiffsWallContent(WallScope(null, "All changes"), files, FileSummaries(emptyMap())))
            val view = wall.view

            view.toggleChat(a)
            view.toggleChat(b)
            val draftedB = view.chatWindow(b)!!
            draftedB.input.text = "Draft across scopes"

            // Scope change clears chatOpen; non-drafted panels must be released while drafted ones survive.
            val subsetScope = WallScope(listOf(a, c), "Subset")
            wall.show(DiffsWallContent(subsetScope, listOf(aFile, cFile), FileSummaries(emptyMap())))
            assertNull("Non-drafted panel from previous scope should be released", view.chatWindow(a))
            assertTrue("Drafted panel from previous scope should be kept", view.chatWindow(b) === draftedB)

            // Same scope with a removed file releases the removed file's non-drafted panel.
            view.toggleChat(a)
            view.toggleChat(c)
            val openA = view.chatWindow(a)!!
            assertNotNull(view.chatWindow(c))
            wall.show(DiffsWallContent(subsetScope, listOf(aFile), FileSummaries(emptyMap())))
            assertNull("Removed file's non-drafted panel should be released", view.chatWindow(c))
            assertTrue("Surviving open panel should remain", view.chatWindow(a) === openA)
        }
}

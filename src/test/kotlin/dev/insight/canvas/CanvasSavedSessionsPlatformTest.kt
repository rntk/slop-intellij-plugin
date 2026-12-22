package dev.insight.canvas

import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import dev.insight.codereview.SkipReason
import dev.insight.context.ContextScopeKind
import dev.insight.core.readSynchronously
import dev.insight.testing.descendants
import java.nio.file.Files
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JList

/** Saved canvas sessions: their list, reopening them and reading what they visited. */
class CanvasSavedSessionsPlatformTest : LightJavaCodeInsightFixtureTestCase() {
    private val saved = mutableListOf<String>()

    override fun tearDown() {
        try {
            saved.forEach { CanvasSessionStore.forProject(project)!!.delete(it) }
            TestDialogManager.setTestDialog(TestDialog.DEFAULT)
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private fun save(rootPath: String): CanvasSession {
        val session = CanvasSession.new(rootPath)
        assertTrue(CanvasSessionStore.forProject(project)!!.save(session))
        saved += session.id
        return session
    }

    fun testTheSessionsListFiltersByFileNameReportsUnopenableSessionsAndDeletesOnConfirmation() {
        save("gone/SessionsAlpha.java")
        val beta = save("gone/SessionsBeta.java")
        val panel = CanvasSessionsPanel(project)
        try {
            val list = descendants(panel).filterIsInstance<JList<*>>().single()

            fun titles() = (0 until list.model.size).map { (list.model.getElementAt(it) as CanvasSessionEntry).title }

            fun button(text: String) = descendants(panel).filterIsInstance<JButton>().single { it.text == text }

            fun shows(text: String) = descendants(panel).filterIsInstance<JLabel>().any { it.text == text }

            fun waitFor(
                message: String,
                condition: () -> Boolean,
            ) = PlatformTestUtil.waitWithEventsDispatching(message, condition, 30)
            waitFor("Saved sessions are listed") { "SessionsBeta.java" in titles() }

            panel.search.text = "SessionsBeta"
            assertEquals(listOf("SessionsBeta.java"), titles())
            assertEquals(0, list.selectedIndex)
            assertTrue(button("Open session").isEnabled)

            button("Open session").doClick()
            waitFor("The missing source is reported") { shows(sessionSourceUnavailableText("gone/SessionsBeta.java")) }

            TestDialogManager.setTestDialog(TestDialog.NO)
            button("Delete").doClick()
            assertNotNull(CanvasSessionStore.forProject(project)!!.load(beta.id))

            TestDialogManager.setTestDialog(TestDialog.YES)
            button("Delete").doClick()
            waitFor("The session is deleted") { titles().isEmpty() }
            assertNull(CanvasSessionStore.forProject(project)!!.load(beta.id))
            assertFalse(button("Delete").isEnabled)

            panel.search.text = ""
            assertTrue("SessionsAlpha.java" in titles())
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testAFileReopensItsLatestSavedSessionOfTheSameKind() {
        val file = myFixture.addFileToProject("Reopened.java", "class Reopened {}").virtualFile
        val directory = Files.createTempDirectory("canvas-reopen")
        Disposer.register(testRootDisposable) { directory.toFile().deleteRecursively() }
        val store = CanvasSessionStore(directory)

        val fresh = runInCanvasBackground { openCanvasSessionFile(project, file, store) }!!
        val earlier = CanvasSession.new(fresh.rootPath, "Earlier", now = 1)
        assertTrue(store.save(earlier))
        // A directory session of the same path is not a session of the file.
        assertTrue(store.save(CanvasSession.new(fresh.rootPath, "Directory", directory = true).copy(directoryInitialized = true)))

        assertEquals(earlier.id, runInCanvasBackground { openCanvasSessionFile(project, file, store) }!!.session.id)
    }

    fun testTheRootContextPickOffersTheSavedRootAndNothingOnceItIsGone() {
        val file = myFixture.addFileToProject("root/Picked.java", "class Picked {}").virtualFile

        val pick = readSynchronously { sessionRootContextPick(project, file.path) }!!
        assertTrue(pick.candidates.any { it.kind == ContextScopeKind.FILE && it.path?.endsWith("Picked.java") == true })
        val folder = readSynchronously { sessionRootContextPick(project, file.parent.path) }!!
        assertTrue(folder.candidates.any { it.kind == ContextScopeKind.DIRECTORY })
        assertNull(readSynchronously { sessionRootContextPick(project, "root/Missing.java") })
    }

    fun testAWalkReadsEachVisitedFileOnceAndReportsWhatItCannotRead() {
        val a = myFixture.addFileToProject("walk/A.java", "class A {}").virtualFile
        val files = mapOf("walk/A.java" to a, "walk/again/A.java" to a, "walk" to a.parent)

        val snapshot =
            runInCanvasBackground {
                loadCanvasWalk(
                    project,
                    listOf("walk/missing.java", "walk/A.java", "walk/again/A.java", "walk"),
                ) { files[it] }
            }

        assertEquals(listOf("class A {}"), snapshot.files.map { it.text })
        assertEquals(listOf("walk/missing.java", "walk"), snapshot.skipped.map { it.path })
        assertTrue(snapshot.skipped.all { it.reason == SkipReason.UNREADABLE })
        assertEquals(listOf("walk", "walk/A.java", "walk/again/A.java", "walk/missing.java"), snapshot.scope.filePaths)
    }
}

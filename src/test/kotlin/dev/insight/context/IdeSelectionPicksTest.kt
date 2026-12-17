package dev.insight.context

import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.LocalFilePath
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.SimpleContentRevision
import com.intellij.openapi.vcs.history.VcsRevisionNumber
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.SourceSide
import dev.insight.core.readSynchronously
import dev.insight.diff.reviewFilesOfChanges

/** Picks for selections made in IDE views: several files and folders together, and VCS changes. */
class IdeSelectionPicksTest : BasePlatformTestCase() {
    fun testSeveralEntriesGiveTheWholeSelectionThenEachEntry() {
        val a = myFixture.addFileToProject("src/a/A.kt", "class A\n").virtualFile
        myFixture.addFileToProject("src/a/inner/B.kt", "class B\n")
        val c = myFixture.addFileToProject("src/C.kt", "class C\n").virtualFile
        val folder = a.parent

        val pick = readSynchronously { multiFilePick(project, listOf(folder, c)) }!!

        val kinds = pick.candidates.map { it.kind }
        assertEquals(listOf(ContextScopeKind.CHANGE, ContextScopeKind.DIRECTORY, ContextScopeKind.FILE), kinds)
        val whole = pick.candidates.first()
        assertFalse(whole.isPatch)
        assertEquals(listOf("A.kt", "B.kt", "C.kt"), whole.files.map { it.substringAfterLast('/') }.sorted())
        assertTrue(whole.text.contains("class B"))
        assertEquals(whole.files, pick.data[ContextKeys.LINKED_FILES]!!.map { it.path })
        assertEquals(0, pick.defaultIndex)
    }

    fun testOnlyFilesAreLabelledAsSelectedFiles() {
        val a = myFixture.addFileToProject("A.kt", "class A\n").virtualFile
        val b = myFixture.addFileToProject("B.kt", "class B\n").virtualFile

        val pick = readSynchronously { multiFilePick(project, listOf(a, b)) }!!

        assertEquals("Selected files", pick.candidates.first().label)
        assertEquals(3, pick.candidates.size)
    }

    private fun projectDirectory() = project.guessProjectDir()!!.path

    fun testChangesOutsideTheProjectDirectoryOrNamingCredentialsAreLeftOut() {
        fun change(path: String) =
            Change(null, SimpleContentRevision("secret-content\n", LocalFilePath(path, false), VcsRevisionNumber.Int(1)))
        val inside = change("${projectDirectory()}/src/Ok.kt")
        val withheld =
            listOf(
                change("${projectDirectory()}/.env"),
                change("${projectDirectory()}/keys/id_rsa"),
                change("${projectDirectory()}/../outside/Other.kt"),
                change("/nowhere/src/Other.kt"),
            )

        val files = reviewFilesOfChanges(project, withheld + inside)

        assertEquals(listOf("src/Ok.kt"), files.map { it.path })
    }

    fun testChangesBecomeReviewFilesWithTheirDiff() {
        val path = LocalFilePath("${projectDirectory()}/src/A.kt", false)
        val revision = VcsRevisionNumber.Int(1)
        val modified =
            Change(
                SimpleContentRevision("val x = 1\n", path, revision),
                SimpleContentRevision("val x = 2\n", path, VcsRevisionNumber.Int(2)),
                FileStatus.MODIFIED,
            )
        val added = Change(null, SimpleContentRevision("new\n", LocalFilePath("${projectDirectory()}/src/B.kt", false), revision))

        val files = reviewFilesOfChanges(project, listOf(modified, added))

        assertEquals(listOf("modified", "added"), files.map { it.status })
        assertTrue(files[0].patch.contains("-val x = 1"))
        assertTrue(files[0].patch.contains("+val x = 2"))
        assertFalse(files[0].workingTree)
        val pick = reviewDiffPick(project, ContextOrigin.OTHER, files[0], null, SourceSide.AFTER, files)
        assertEquals(ContextScopeKind.CHANGE, pick.candidates.last().kind)
        assertEquals(
            2,
            pick.candidates
                .last()
                .files.size,
        )
    }
}

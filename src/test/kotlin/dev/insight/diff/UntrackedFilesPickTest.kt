package dev.insight.diff

import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.HeavyPlatformTestCase
import dev.insight.context.ContextKey
import dev.insight.context.ContextScopeKind
import dev.insight.core.readSynchronously
import java.nio.file.Files
import java.nio.file.Path

/** Untracked files are read from the local disk, so this needs a project that lives there. */
class UntrackedFilesPickTest : HeavyPlatformTestCase() {
    private fun untracked(
        name: String,
        text: String,
    ): UntrackedFile {
        val path = Path.of(project.basePath!!, name)
        Files.createDirectories(path.parent)
        Files.writeString(path, text)
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)!!
        return UntrackedFile(name, path.toString())
    }

    fun testOneFileIsPickedAsItsTextAndSeveralAsOneScopeSkippingMissingFiles() {
        val one = untracked("one.txt", "alpha\nbeta\n")
        val two = untracked("two.txt", "gamma\n")
        val gone = UntrackedFile("gone.txt", "${project.basePath}/gone.txt")

        assertNull(readSynchronously { untrackedFilesPick(project, listOf(gone)) })
        val single = readSynchronously { untrackedFilesPick(project, listOf(gone, one, one)) }!!
        assertEquals("alpha\nbeta\n", single.candidates.single { it.kind == ContextScopeKind.FILE }.text)

        val mark = ContextKey<String>("untrackedFilesPickTest.mark")
        val several = readSynchronously { untrackedFilesPick(project, listOf(one, two)) { it.put(mark, "seen") } }!!
        assertEquals(
            2,
            several.candidates
                .first()
                .files.size,
        )
        assertEquals("seen", several.data[mark])
    }
}

package dev.insight.codereview

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.testFramework.LightVirtualFile
import dev.insight.model.CodeScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeScopeWatchTest {
    private class PathFile(
        private val fullPath: String,
    ) : LightVirtualFile(fullPath.substringAfterLast('/')) {
        override fun getPath() = fullPath
    }

    private fun changed(path: String): VFileEvent = VFileContentChangeEvent(null, PathFile(path), 0, 1)

    /** A file that appeared; the light folder does not find it, so the event has no file. */
    private fun created(path: String): VFileEvent =
        VFileCreateEvent(null, PathFile(path.substringBeforeLast('/')), path.substringAfterLast('/'), false, null, null, null)

    private fun CodeScopeWatch.sees(
        event: VFileEvent,
        inContent: (VirtualFile) -> Boolean = { true },
    ) = affectedBy(event, inContent)

    @Test
    fun `a folder scope follows its content without excluded and private files`() {
        val watch = CodeScopeWatch(CodeScope("src", "/p/src", excludes = listOf("gen/")))
        assertTrue(watch.sees(changed("/p/src/a.kt")))
        assertFalse(watch.sees(changed("/p/srcs/a.kt")))
        assertFalse(watch.sees(changed("/p/src/gen/a.kt")))
        assertFalse(watch.sees(changed("/p/src/.idea/workspace.xml")))
        assertFalse("Build output is not content", watch.sees(changed("/p/src/out/a.class")) { false })
    }

    @Test
    fun `an entry scope follows its files and any new project file`() {
        val watch = CodeScopeWatch(CodeScope("src/Main.kt", "/p/src/Main.kt", entry = true), setOf("/p/lib/Used.kt"))
        assertTrue(watch.sees(changed("/p/src/Main.kt")) { false })
        assertTrue(watch.sees(changed("/p/lib/Used.kt")))
        assertFalse("An edit elsewhere resolves nothing new", watch.sees(changed("/p/lib/Other.kt")))
        assertTrue(watch.sees(created("/p/lib/New.kt")))
        assertFalse(watch.sees(created("/p/.idea/New.xml")))
    }

    @Test
    fun `a fixed list of files follows only those files`() {
        val watch = CodeScopeWatch(CodeScope("walk", "/p", filePaths = listOf("a.kt")), setOf("/p/a.kt"))
        assertTrue(watch.sees(changed("/p/a.kt")) { false })
        assertFalse(watch.sees(changed("/p/b.kt")))
        assertFalse(watch.sees(created("/p/c.kt")))
    }

    @Test
    fun `the same files under another label are the same scope`() {
        val scope = CodeScope("walk", "/p", filePaths = listOf("a.kt"), label = "Walk")
        assertTrue(scope.sameFiles(scope.copy(label = "Other")))
        val others =
            listOf(scope.copy(excludes = listOf("x")), scope.copy(filePaths = null), scope.copy(entry = true), scope.copy(path = "w"))
        assertEquals(emptyList<CodeScope>(), others.filter { scope.sameFiles(it) })
    }
}

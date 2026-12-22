package dev.insight.review.ui

import dev.insight.codereview.CodeFile
import dev.insight.context.ContextScopeKind
import org.junit.Assert.assertEquals
import org.junit.Test

class EntrySelectionPicksTest {
    private val files =
        listOf("a/One.kt", "a/b/Two.kt", "a/b/Three.kt", "c/Four.kt", "ab/Five.kt").map { CodeFile(it, "/p/$it", "") }

    private fun paths(vararg entries: String) = sourcesOfEntries(files, entries.toList()).map { it.path }

    @Test
    fun `a file entry covers only itself`() {
        assertEquals(listOf("c/Four.kt"), paths("c/Four.kt"))
    }

    @Test
    fun `a folder entry covers the files beneath it and not a sibling that shares its prefix`() {
        assertEquals(listOf("a/One.kt", "a/b/Two.kt", "a/b/Three.kt"), paths("a"))
    }

    @Test
    fun `overlapping entries list each file once in source order`() {
        assertEquals(listOf("a/One.kt", "a/b/Two.kt", "a/b/Three.kt", "c/Four.kt"), paths("c/Four.kt", "a/b", "a"))
    }

    @Test
    fun `an empty or unknown entry covers nothing`() {
        assertEquals(emptyList<String>(), paths("", "zzz"))
    }

    @Test
    fun `the selected files form one change scope counting the selected tree items`() {
        val scope = selectedSourcesScope(files.take(2), entryCount = 3)

        assertEquals(ContextScopeKind.CHANGE, scope.kind)
        assertEquals("Selection (3 items)", scope.label)
        assertEquals(listOf("a/One.kt", "a/b/Two.kt"), scope.files)
        assertEquals(false, scope.isPatch)
    }
}

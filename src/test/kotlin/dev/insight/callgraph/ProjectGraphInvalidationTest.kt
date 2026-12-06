package dev.insight.callgraph

import dev.insight.graph.SymbolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ProjectGraphInvalidationTest {
    private fun signature(
        name: String,
        container: String = "",
    ) = DeclarationSignature(SymbolKind.FUNCTION, name, container, null)

    private fun resolution(
        path: String,
        stamp: FileStamp = FileStamp(1, 1),
        declarations: List<DeclarationSignature> = emptyList(),
        files: Set<String> = emptySet(),
        directories: Set<String> = emptySet(),
        names: Set<String> = emptySet(),
        unresolved: Boolean = false,
    ) = CachedFileResolution(
        path,
        stamp,
        declarations,
        files,
        directories,
        names,
        unresolved,
        emptyList(),
        emptyList(),
        emptyList(),
        emptyList(),
        emptyList(),
        emptyList(),
    )

    private fun snapshot(
        vararg files: CachedFileResolution,
        ext: Long = 1,
        roots: Long = 1,
    ) = ProjectGraphSnapshot(ext, roots, files.associateBy { it.filePath })

    private val a = resolution("/p/a.kt", declarations = listOf(signature("alpha")), files = setOf("/p/b.kt"), names = setOf("beta"))
    private val b = resolution("/p/b.kt", declarations = listOf(signature("beta")))
    private val c = resolution("/p/c.kt", declarations = listOf(signature("gamma")), names = setOf("gamma"))
    private val stamps = mapOf("/p/a.kt" to FileStamp(1, 1), "/p/b.kt" to FileStamp(1, 1), "/p/c.kt" to FileStamp(1, 1))
    private val declarations = mapOf("/p/a.kt" to a.declarations, "/p/b.kt" to b.declarations, "/p/c.kt" to c.declarations)

    @Test
    fun `unchanged files are reused`() {
        val invalidation = ProjectGraphInvalidation.compute(snapshot(a, b, c), 1, 1, stamps, declarations)
        assertEquals(3, invalidation.size)
        assertSame(a, invalidation.reusable("/p/a.kt"))
    }

    @Test
    fun `nothing is reused without a snapshot or after extension or root changes`() {
        assertEquals(0, ProjectGraphInvalidation.compute(null, 1, 1, stamps, declarations).size)
        assertEquals(0, ProjectGraphInvalidation.compute(snapshot(a, b, c), 2, 1, stamps, declarations).size)
        assertEquals(0, ProjectGraphInvalidation.compute(snapshot(a, b, c), 1, 2, stamps, declarations).size)
    }

    @Test
    fun `a body edit invalidates the file and files referencing it`() {
        val edited = stamps + ("/p/b.kt" to FileStamp(2, 2))
        val invalidation = ProjectGraphInvalidation.compute(snapshot(a, b, c), 1, 1, edited, declarations)
        assertNull(invalidation.reusable("/p/b.kt"))
        assertNull(invalidation.reusable("/p/a.kt"))
        assertSame(c, invalidation.reusable("/p/c.kt"))
    }

    @Test
    fun `a new declaration invalidates files naming it and files with unresolved references`() {
        val unresolved = resolution("/p/d.kt", unresolved = true)
        val named = resolution("/p/e.kt", names = setOf("delta"))
        val newFile = "/p/new/f.kt"
        val currentStamps = stamps + mapOf("/p/d.kt" to FileStamp(1, 1), "/p/e.kt" to FileStamp(1, 1), newFile to FileStamp(1, 1))
        val currentDeclarations = declarations + (newFile to listOf(signature("delta")))
        val invalidation = ProjectGraphInvalidation.compute(snapshot(a, b, c, unresolved, named), 1, 1, currentStamps, currentDeclarations)
        assertNull(invalidation.reusable(newFile))
        assertNull(invalidation.reusable("/p/d.kt"))
        assertNull(invalidation.reusable("/p/e.kt"))
        assertSame(a, invalidation.reusable("/p/a.kt"))
    }

    @Test
    fun `a deleted file invalidates referencing files and directory imports`() {
        val importer = resolution("/p/g.kt", directories = setOf("/p"))
        val invalidation =
            ProjectGraphInvalidation.compute(
                snapshot(a, b, c, importer),
                1,
                1,
                stamps - "/p/b.kt" + ("/p/g.kt" to FileStamp(1, 1)),
                declarations - "/p/b.kt",
            )
        assertNull(invalidation.reusable("/p/a.kt"))
        assertNull(invalidation.reusable("/p/g.kt"))
        assertSame(c, invalidation.reusable("/p/c.kt"))
    }

    @Test
    fun `identifiers are collected from expressions`() {
        val names = hashSetOf<String>()
        collectIdentifiers("service.load(\$id, user_name) + 2", names)
        assertEquals(setOf("service", "load", "\$id", "user_name"), names)
    }
}

package dev.insight.review.ui

import com.intellij.testFramework.ApplicationRule
import dev.insight.codereview.CodeFile
import dev.insight.diff.ReviewFile
import dev.insight.review.ReviewSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.ClassRule
import org.junit.Test

class AtomSourceIndexCacheTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    private val fileA = parserFile
    private val fileB = writerFile

    @Test
    fun `whole diff card and prewarm cache avoid building patch index synchronously on EDT`() {
        val rows = (1..450).joinToString("\n") { "+added line $it" }
        val patchA = "@@ -1,0 +1,450 @@\n$rows\n"
        val patchB = "@@ -1,0 +1,450 @@\n$rows\n"
        val diffA = ReviewFile("src/A.kt", "/repo/src/A.kt", null, "added", patchA, "a")
        val diffB = ReviewFile("src/B.kt", "/repo/src/B.kt", null, "added", patchB, "b")
        val cache = AtomSourceIndexCache()
        val cards = AtomSourceCards(null, null, indexes = cache) { 400 }

        cards.file(diffA, 600, 1.0)
        assertNull(cache.cachedPatchIndex(diffA))

        var count = 0
        cache.prewarmPatches(listOf(diffA, diffB)) { count++ > 0 }
        assertNotNull(cache.cachedPatchIndex(diffA))
        assertNull(cache.cachedPatchIndex(diffB))
    }

    @Test
    fun `the source index cache keeps current snapshots and ignores prewarm for retired snapshots`() {
        val old = CodeFile("src/A.kt", "/repo/src/A.kt", "val old = 0")
        val current = CodeFile(old.path, old.absolutePath, "val current = 1")
        val cache = AtomSourceIndexCache()
        cache.textIndex(old)
        cache.textIndex(current)
        cache.prewarmPatches(listOf(fileA, fileB)) { false }
        val currentText = cache.cachedTextIndex(current)
        val currentPatch = cache.cachedPatchIndex(fileA)
        assertNotNull(currentText)
        assertNotNull(currentPatch)

        cache.retain(listOf(current, fileA))
        cache.textIndex(old)
        cache.prewarmPatches(listOf(fileB)) { false }
        assertNull(cache.cachedTextIndex(old))
        assertNull(cache.cachedPatchIndex(fileB))
        assertSame(currentText, cache.cachedTextIndex(current))
        assertSame(currentPatch, cache.cachedPatchIndex(fileA))
    }

    @Test
    fun `source indexes survive new text instances and stay within the cache budget`() {
        val file = CodeFile("A.kt", "/repo/A.kt", "a\nb\n")
        var reads = 0
        val deferred =
            object : ReviewSource by file {
                override val text: String
                    get() {
                        reads++
                        return String(file.text.toCharArray())
                    }
            }
        val cache = AtomSourceIndexCache(budgetBytes = 180)
        val other = CodeFile("B.kt", "/repo/B.kt", "c\nd\n")
        cache.retain(listOf(deferred, other))
        assertEquals(0, reads)
        val original = cache.textIndex(deferred)
        assertEquals("b", original?.slice(2..2))
        assertSame(original, cache.textIndex(deferred))
        assertSame(original, cache.textIndex(file))
        assertEquals(1, reads)
        cache.textIndex(other)
        assertNull(cache.cachedTextIndex(deferred))
        assertNotSame(original, cache.textIndex(deferred))
        assertEquals(2, reads)
    }
}

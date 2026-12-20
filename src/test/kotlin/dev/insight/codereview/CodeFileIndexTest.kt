package dev.insight.codereview

import dev.insight.review.SourceChunk
import dev.insight.review.reviewFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class CodeFileIndexTest {
    @get:Rule val temp = TemporaryFolder()

    private val limits = CodeLimits()

    private fun facts(
        modified: Long = 10,
        length: Long = 20,
    ) = CodeFileFacts(
        path = "src/a.kt",
        modified = modified,
        length = length,
        fileTypeName = "Kotlin",
        fingerprint = "f1",
        lineCount = 3,
        textLength = 19,
        utf8Size = 20,
        chunks = listOf(SourceChunk(0, 1..2, "h0"), SourceChunk(1, 3..3, "h1")),
    )

    @Test
    fun `facts survive a save and reload and match only unchanged metadata`() {
        val file = temp.root.toPath().resolve("cache/code-files.idx")
        CodeFileIndex(file).apply {
            put("/p/src/a.kt", facts(), limits)
            put("/p/min.js", CodeFileFacts("min.js", 5, 6, "JavaScript", SkipReason.MINIFIED), limits)
            save()
        }
        assertTrue(Files.exists(file))
        val reloaded = CodeFileIndex(file)
        assertEquals(facts(), reloaded.lookup("/p/src/a.kt", 10, 20, "Kotlin", limits))
        assertEquals(SkipReason.MINIFIED, reloaded.lookup("/p/min.js", 5, 6, "JavaScript", limits)?.skipped)
        assertNull("modified", reloaded.lookup("/p/src/a.kt", 11, 20, "Kotlin", limits))
        assertNull("length", reloaded.lookup("/p/src/a.kt", 10, 21, "Kotlin", limits))
        assertNull("file type", reloaded.lookup("/p/src/a.kt", 10, 20, "Text", limits))
        assertNull("limits", reloaded.lookup("/p/src/a.kt", 10, 20, "Kotlin", CodeLimits(maxFileChars = 5)))
        assertNull("unknown", reloaded.lookup("/p/src/b.kt", 10, 20, "Kotlin", limits))
    }

    @Test
    fun `facts of other limits are dropped`() {
        val index = CodeFileIndex(temp.root.toPath().resolve("code-files.idx"))
        index.put("/p/src/a.kt", facts(), limits)
        index.put("/p/src/b.kt", facts(), CodeLimits(maxFileChars = 5))
        assertEquals(1, index.size)
        assertNull(index.lookup("/p/src/a.kt", 10, 20, "Kotlin", limits))
    }

    @Test
    fun `entries not seen for the maximum age are dropped on save`() {
        var now = 1_000L
        val file = temp.root.toPath().resolve("code-files.idx")
        val index = CodeFileIndex(file, maxAgeMillis = 100) { now }
        index.put("/p/old.kt", facts(), limits)
        now = 1_050
        index.put("/p/new.kt", facts(), limits)
        now = 1_120
        index.save()
        val reloaded = CodeFileIndex(file, maxAgeMillis = 100) { now }
        assertNull(reloaded.lookup("/p/old.kt", 10, 20, "Kotlin", limits))
        assertEquals(facts(), reloaded.lookup("/p/new.kt", 10, 20, "Kotlin", limits))
    }

    @Test
    fun `a corrupt or foreign file reads as empty and is replaced`() {
        val file = temp.root.toPath().resolve("code-files.idx")
        Files.write(file, byteArrayOf(1, 2, 3))
        val index = CodeFileIndex(file)
        assertNull(index.lookup("/p/src/a.kt", 10, 20, "Kotlin", limits))
        index.put("/p/src/a.kt", facts(), limits)
        index.save()
        assertEquals(facts(), CodeFileIndex(file).lookup("/p/src/a.kt", 10, 20, "Kotlin", limits))
    }

    @Test
    fun `an unchanged index is not rewritten`() {
        val file = temp.root.toPath().resolve("code-files.idx")
        val index = CodeFileIndex(file)
        index.put("/p/src/a.kt", facts(), limits)
        index.save()
        Files.delete(file)
        // The same facts again change nothing.
        index.put("/p/src/a.kt", facts(), limits)
        index.save()
        assertFalse(Files.exists(file))
        index.put("/p/src/a.kt", facts(modified = 11), limits)
        index.save()
        assertTrue(Files.exists(file))
    }

    @Test
    fun `a deferred file reads its text on first use`() {
        val text = "fun a() = 1\nfun b() = 2\n"
        var reads = 0
        val file =
            CodeFile.deferred(
                path = "src/a.kt",
                absolutePath = "/p/src/a.kt",
                fingerprint = reviewFingerprint("code", "src/a.kt", text),
                chunks = emptyList(),
                stamp = 1,
                length = text.length.toLong(),
                fileTypeName = "Kotlin",
                lineCount = 2,
                textLength = text.length,
                utf8Size = text.length,
                store = null,
            ) {
                reads++
                text
            }
        assertTrue(file.deferred)
        assertTrue(file.textNeedsMaterialization)
        assertEquals(0, reads)
        assertEquals(2, file.lineCount)
        assertEquals(text, file.text)
        assertEquals("fun b() = 2", file.lines(2..2))
        assertEquals(1, reads)
    }

    @Test
    fun `changed deferred text invalidates the file even if an equal capture is cached`() {
        val text = "one\ntwo\nthree\n"
        val fingerprint = reviewFingerprint("code", "src/a.kt", text)
        val captured =
            CodeFile.deferred("src/a.kt", "/p/src/a.kt", fingerprint, emptyList(), 1, 14, null, 3, 14, 14, null) { text }
        assertEquals(text, captured.text)
        var invalidations = 0
        val file =
            CodeFile.deferred(
                path = "src/a.kt",
                absolutePath = "/p/src/a.kt",
                fingerprint = fingerprint,
                chunks = emptyList(),
                stamp = 1,
                length = 14,
                fileTypeName = "Kotlin",
                lineCount = 3,
                textLength = 14,
                utf8Size = 14,
                store = null,
                onInvalidated = { invalidations++ },
            ) { "one\n" }
        assertThrows(IllegalStateException::class.java) { file.text }
        assertThrows(IllegalStateException::class.java) { file.lines(1..3) }
        assertTrue(file.invalidated)
        assertEquals(1, invalidations)
        assertEquals(text, captured.text)
    }

    @Test
    fun `a deferred file that cannot be read again cannot provide evidence`() {
        val file =
            CodeFile.deferred("a.kt", "/p/a.kt", "f", emptyList(), 1, 3, null, 1, 3, 3, null) { null }
        assertThrows(IllegalStateException::class.java) { file.text }
        assertThrows(IllegalStateException::class.java) { file.lines(1..1) }
        assertTrue(file.invalidated)
    }
}

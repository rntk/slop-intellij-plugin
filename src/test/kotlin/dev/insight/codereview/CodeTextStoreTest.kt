package dev.insight.codereview

import dev.insight.review.reviewFingerprint
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class CodeTextStoreTest {
    private val directory = Files.createTempDirectory("code-text-store-test")

    @After
    fun cleanUp() {
        directory.toFile().deleteRecursively()
    }

    @Test
    fun `written bytes read back and equal fingerprints are written once`() {
        CodeTextStore(directory).use { store ->
            val first = store.put("a", byteArrayOf(1, 2, 3))!!
            val second = store.put("b", byteArrayOf(4, 5))!!
            assertSame(first, store.put("a", byteArrayOf(1, 2, 3)))
            assertArrayEquals(byteArrayOf(1, 2, 3), store.read(first))
            assertArrayEquals(byteArrayOf(4, 5), store.read(second))
            assertEquals(1, store.liveSegmentFiles.size)
        }
    }

    @Test
    fun `a full segment rolls over and closing deletes every segment file`() {
        val store = CodeTextStore(directory, segmentBytes = 4)
        val first = store.put("a", byteArrayOf(1, 2, 3))!!
        val second = store.put("b", byteArrayOf(4, 5, 6))!!
        assertEquals(2, store.liveSegmentFiles.size)
        assertArrayEquals(byteArrayOf(1, 2, 3), store.read(first))
        assertArrayEquals(byteArrayOf(4, 5, 6), store.read(second))
        val files = store.liveSegmentFiles
        store.close()
        files.forEach { assertFalse(Files.exists(it)) }
    }

    @Test
    fun `a spilled file keeps no text on the heap and reads the captured text back`() {
        CodeTextStore(directory).use { store ->
            val text = "fun a() = 1\n// αβγ\n".repeat(200)
            val file = spilled("src/a.kt", text, store)
            assertTrue(file.spilled)
            file.dropText()
            assertEquals(text, file.text)
            assertEquals("// αβγ", file.lines(2..2))
            assertEquals(text.length, file.textLength)
            assertEquals(400, file.lineCount)
        }
    }

    @Test
    fun `text that cannot round-trip through UTF-8 stays on the heap`() {
        CodeTextStore(directory).use { store ->
            val text = "val s = \"\uD800\"\n"
            val file = spilled("src/s.kt", text, store)
            assertFalse(file.spilled)
            assertEquals(text, file.text)
        }
    }

    @Test
    fun `a scan read does not enter the shared text cache`() {
        CodeTextStore(directory).use { store ->
            val text = "fun a() = 1\n".repeat(50)
            val file = spilled("src/scan.kt", text, store)
            file.dropText()
            val base = CodeFile.cachedTextCount()
            assertEquals(text, file.scanText)
            assertEquals(base, CodeFile.cachedTextCount())
            assertEquals(text, file.text)
            assertEquals(base + 1, CodeFile.cachedTextCount())
        }
    }

    @Test
    fun `a closed store leaves files on the heap`() {
        val store = CodeTextStore(directory).apply { close() }
        val file = spilled("src/a.kt", "fun a() = 1\n", store)
        assertFalse(file.spilled)
        file.dropText()
        assertEquals("fun a() = 1\n", file.text)
    }

    @Test
    fun `closing a store drops its cached texts but keeps other stores' texts`() {
        val other = CodeTextStore(Files.createTempDirectory(directory, "other"))
        val store = CodeTextStore(directory)
        try {
            val kept = spilled("src/kept.kt", "val kept = 1\n".repeat(50), other)
            val closing = (1..3).map { spilled("src/c$it.kt", "val c$it = $it\n".repeat(50), store) }
            kept.dropText()
            closing.forEach { it.dropText() }
            val base = CodeFile.cachedTextCount()
            kept.text
            closing.forEach { it.text }
            assertEquals(base + 4, CodeFile.cachedTextCount())
            store.close()
            assertEquals(base + 1, CodeFile.cachedTextCount())
            assertEquals("val kept = 1\n".repeat(50), kept.text)
        } finally {
            store.close()
            other.close()
        }
        assertEquals(0, other.liveSegmentFiles.size)
    }

    private fun spilled(
        path: String,
        text: String,
        store: CodeTextStore,
    ) = CodeFile(path, "/repo/$path", text, reviewFingerprint("code", path, text), emptyList(), -1, text.length.toLong(), null, store)
}

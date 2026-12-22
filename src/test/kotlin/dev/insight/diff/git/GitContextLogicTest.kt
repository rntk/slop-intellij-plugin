package dev.insight.diff.git

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class GitContextLogicTest {
    @Test
    fun `pathspec file ends each path with a NUL`() {
        assertArrayEquals(byteArrayOf(), commitPathspecBytes(emptyList()))
        assertArrayEquals("a b.kt\u0000é/c.kt\u0000".toByteArray(Charsets.UTF_8), commitPathspecBytes(listOf("a b.kt", "é/c.kt")))
    }

    @Test
    fun `notification body escapes markup and breaks lines`() {
        assertEquals("", notificationBody(emptyList()))
        assertEquals("a &lt;b&gt; &amp; c<br>d", notificationBody(listOf("a <b> & c", "d")))
    }

    @Test
    fun `parseBatchCheckSizes parses valid entries, omits missing and ambiguous, rejects mismatched count`() {
        val specs = listOf("HEAD:a.kt", "HEAD:with space.kt", "HEAD:missing file.kt", "HEAD:ambig.kt", "HEAD:empty.kt")
        val output =
            listOf(
                "blob 1234",
                "blob 56",
                "HEAD:missing file.kt missing",
                "HEAD:ambig.kt ambiguous",
                "blob 0",
            )
        assertEquals(
            mapOf("HEAD:a.kt" to 1234L, "HEAD:with space.kt" to 56L, "HEAD:empty.kt" to 0L),
            parseBatchCheckSizes(specs, output),
        )
        assertEquals(emptyMap<String, Long>(), parseBatchCheckSizes(specs, output.dropLast(1)))
    }
}

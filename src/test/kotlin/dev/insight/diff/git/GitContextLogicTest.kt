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
}

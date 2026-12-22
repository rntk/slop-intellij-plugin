package dev.insight.review

import org.junit.Assert.assertEquals
import org.junit.Test

class TextLinesTest {
    private val texts = listOf("", "\n", "\r\n", "\r", "a", "a\n", "a\r\nb", "a\rb\r", "\n\na\n\n", "a\r\r\nb\nc", "a\n\rb")

    @Test
    fun `counts and slices match a full split`() {
        for (text in texts) {
            val all = text.lines()
            assertEquals(all.size, splitLineCount(text))
            for (first in 1..all.size + 1) {
                for (last in first - 1..all.size + 1) {
                    val expected = all.filterIndexed { index, _ -> index + 1 in first..last }
                    assertEquals("$first..$last", expected, linesBetween(text, first, last))
                }
            }
        }
    }

    @Test
    fun `a final line break adds no content row`() {
        for (text in texts) {
            val rows =
                text
                    .replace("\r\n", "\n")
                    .replace('\r', '\n')
                    .removeSuffix("\n")
                    .split('\n')
            assertEquals(rows.size, contentLineCount(text))
        }
    }

    @Test
    fun `a bare carriage return can stay inside its row`() {
        for (text in texts) {
            val rows = text.replace("\r\n", "\n").removeSuffix("\n").split('\n')
            val count = contentLineCount(text, bareCr = false)
            assertEquals(rows.size, count)
            assertEquals(rows, linesBetween(text, 1, count, bareCr = false))
        }
    }
}

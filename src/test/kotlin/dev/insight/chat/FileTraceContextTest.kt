package dev.insight.chat

import dev.insight.agent.TraceDocument
import dev.insight.agent.TraceKey
import org.junit.Assert.assertEquals
import org.junit.Test

class FileTraceContextTest {
    @Test
    fun `only readable whole project files offer context`() {
        val cases =
            listOf(
                Triple("Source", "a\nb\n", true),
                Triple("Project 2", "a\nb\n", true),
                Triple("Diff", "a\nb\n", false),
                Triple("Before", "a\nb\n", false),
                Triple("After", "a\nb\n", false),
                Triple("Unavailable", "", false),
                Triple("Source", "", false),
            )
        for ((kind, text, offered) in cases) {
            val document = TraceDocument(TraceKey("src/A.kt", kind), text)
            assertEquals("$kind '$text'", offered, traceDocumentHasContext(document))
        }
    }
}

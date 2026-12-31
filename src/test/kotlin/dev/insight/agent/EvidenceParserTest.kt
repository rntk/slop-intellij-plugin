package dev.insight.agent

import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class EvidenceParserTest {
    private val source = TraceKey("A.kt", "Source")
    private val message = LlmMessage(LlmRole.TOOL, """{"path":"A.kt","code":"one"}""")

    private fun state(
        text: String,
        version: Int,
        changed: Int,
        parsed: Map<Pair<LlmRole, String>, MessageEvidence> = emptyMap(),
    ) = ExtractionState(mapOf(source to TraceDocument(source, text)), version, mapOf("A.kt" to changed), parsed)

    @Test fun `a message is parsed again only after a document it consulted changed`() {
        val id = message.role to message.content
        val first = extractEvidence(listOf(message), state("one\ntwo", 1, 1))
        assertEquals(listOf(0..2), first.evidence[source])

        val reused = extractEvidence(listOf(message), state("one\ntwo", 2, 1, first.parsed))
        assertSame(first.parsed[id], reused.parsed[id])

        val reparsed = extractEvidence(listOf(message), state("two", 3, 3, first.parsed))
        assertNotSame(first.parsed[id], reparsed.parsed[id])
        assertEquals(emptyMap<TraceKey, List<IntRange>>(), reparsed.evidence)
    }

    @Test fun `only tool data that cannot be parsed is counted`() {
        val messages =
            listOf(
                LlmMessage(LlmRole.TOOL, """{"path":"""),
                LlmMessage(LlmRole.TOOL, "Error: no such file"),
                LlmMessage(LlmRole.USER, """{"path":"""),
            )

        assertEquals(1, extractEvidence(messages, state("one", 1, 1)).unparsed)
    }

    @Test fun `numbered rows may contain line separators other than a line feed`() {
        val text = "a\u2028b\n\u0085\nend"
        val numbered = LlmMessage(LlmRole.USER, """{"files":[{"path":"A.kt","code":"1|a\u2028b\n2|\u0085\n3|end"}]}""")
        val found = extractEvidence(listOf(numbered), state(text, 1, 1)).evidence.getValue(source)
        assertEquals(text.length - 2, found.sumOf { it.last - it.first + 1 })
    }
}

package dev.insight.review

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.review.SummarySource.Claim
import dev.insight.review.SummarySource.Rows
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewSummaryPageReducerTest {
    private fun page(
        row: Int,
        text: String = "line $row",
    ): SummaryEvidencePage {
        val evidence = JsonObject().apply { addProperty("patch", "$row|+$text") }
        return SummaryEvidencePage(evidence = evidence, rows = row..row, changedRows = setOf(row))
    }

    @Test fun `single page summarizes directly without reduction and keeps evidence intact`() =
        runBlockingWithTimeout {
            val sourcePage = page(3)
            val requests = mutableListOf<CompletionRequest>()
            val reducer = ReviewSummaryPageReducer(attempts = 3, maxGroupSize = 2)

            val summary =
                reducer.summarize(
                    system = "leaf-system",
                    branchSystem = "branch-system",
                    location = "src/Foo.kt",
                    evidenceKind = "code",
                    pages = listOf(sourcePage),
                    input = { it },
                ) { request ->
                    requests += request
                    val node =
                        JsonParser
                            .parseString(request.messages.last().content)
                            .asJsonObject["nodes"]
                            .asJsonArray
                            .single()
                            .asJsonObject
                    assertEquals("chunk", node["kind"].asString)
                    assertEquals("src/Foo.kt", node["location"].asString)
                    assertEquals("1 of 1", node["part"].asString)
                    Completion("""{"summaries":[{"id":1,"segments":[{"text":"Updated Foo.","from":["3"]}]}]}""")
                }

            assertEquals(1, requests.size)
            assertEquals(
                "leaf-system",
                requests
                    .single()
                    .messages
                    .first()
                    .content,
            )
            assertEquals("Updated Foo.", summary.text)
            assertEquals(listOf(Rows(3, 3)), summary.segments.single().sources)
            assertFalse(sourcePage.evidence.has("id"))
            assertFalse(sourcePage.evidence.has("part"))
        }

    @Test fun `multi page reduction bounds group size propagates evidence kind and resolves citations`() =
        runBlockingWithTimeout {
            val pages = (1..5).map { page(it) }
            val active = mutableMapOf<String, Int>()
            val peak = mutableMapOf<String, Int>()
            val requests = mutableListOf<CompletionRequest>()
            val reducer = ReviewSummaryPageReducer(attempts = 3, maxGroupSize = 2)

            val summary =
                reducer.summarize(
                    system = "leaf-system",
                    branchSystem = "branch-system",
                    location = "src/Big.kt",
                    evidenceKind = "test",
                    pages = pages,
                    input = { it },
                ) { request ->
                    requests += request
                    val systemPrompt = request.messages.first().content
                    val inFlight = active.getOrDefault(systemPrompt, 0) + 1
                    active[systemPrompt] = inFlight
                    peak[systemPrompt] = maxOf(peak.getOrDefault(systemPrompt, 0), inFlight)
                    yield()
                    active[systemPrompt] = active.getValue(systemPrompt) - 1
                    val node =
                        JsonParser
                            .parseString(request.messages.last().content)
                            .asJsonObject["nodes"]
                            .asJsonArray
                            .single()
                            .asJsonObject
                    if (node["kind"].asString == "chunk") {
                        assertEquals("leaf-system", systemPrompt)
                        val row = node["patch"].asString.substringBefore('|')
                        Completion("""{"summaries":[{"id":1,"segments":[{"text":"Change $row.","from":["$row"]}]}]}""")
                    } else {
                        assertEquals("branch-system", systemPrompt)
                        assertEquals("file", node["kind"].asString)
                        assertEquals("src/Big.kt", node["location"].asString)
                        assertEquals("test", node["evidence_kind"].asString)
                        val children = node["children"].asJsonArray
                        assertTrue("Expected at most 2 children, got ${children.size()}", children.size() in 2..2)
                        val cites =
                            children.map { child ->
                                val childObj = child.asJsonObject
                                assertEquals("test", childObj["evidence_kind"].asString)
                                childObj["claims"]
                                    .asJsonArray
                                    .first()
                                    .asJsonObject["cite"]
                                    .asString
                            }
                        val fromJson = cites.joinToString(",") { "\"$it\"" }
                        Completion("""{"summaries":[{"id":1,"segments":[{"text":"Combined.","from":[$fromJson]}]}]}""")
                    }
                }

            // 5 pages -> 5 leaf calls, then [2, 2, 1] -> 2 reductions -> [2, 1] -> 1 reduction -> [2] -> 1 reduction = 9 total calls.
            assertEquals(9, requests.size)
            assertEquals(mapOf("leaf-system" to 2, "branch-system" to 2), peak)
            assertEquals(listOf(Rows(1, 1), Rows(2, 2), Rows(3, 3), Rows(4, 4), Rows(5, 5)), summary.segments.single().sources)
        }

    @Test fun `rejected model answer retries with feedback and succeeds`() =
        runBlockingWithTimeout {
            val reducer = ReviewSummaryPageReducer(attempts = 2, maxGroupSize = 2)
            var calls = 0

            val summary =
                reducer.summarize(
                    system = "leaf-system",
                    branchSystem = "branch-system",
                    location = "src/Retry.kt",
                    evidenceKind = null,
                    pages = listOf(page(4)),
                    input = { it },
                ) { request ->
                    calls++
                    val node =
                        JsonParser
                            .parseString(request.messages.last().content)
                            .asJsonObject["nodes"]
                            .asJsonArray
                            .single()
                            .asJsonObject
                    if (calls == 1) {
                        assertFalse(node.has("previous_answer_rejected"))
                        Completion("""{"summaries":[{"id":1,"segments":[{"text":"Bad citation.","from":["99"]}]}]}""")
                    } else {
                        assertTrue(node["previous_answer_rejected"].asString.isNotBlank())
                        Completion("""{"summaries":[{"id":1,"segments":[{"text":"Good citation.","from":["4"]}]}]}""")
                    }
                }

            assertEquals(2, calls)
            assertEquals("Good citation.", summary.text)
            assertEquals(listOf(Rows(4, 4)), summary.segments.single().sources)
        }

    @Test fun `exhausted attempts throw with rejection reason`() {
        val reducer = ReviewSummaryPageReducer(attempts = 2, maxGroupSize = 2)

        val error =
            assertThrows(IllegalStateException::class.java) {
                runBlockingWithTimeout {
                    reducer.summarize(
                        system = "leaf-system",
                        branchSystem = "branch-system",
                        location = "src/Fail.kt",
                        evidenceKind = null,
                        pages = listOf(page(1)),
                        input = { it },
                    ) {
                        Completion("""{"summaries":[{"id":1,"segments":[{"text":"Uncited.","from":["99"]}]}]}""")
                    }
                }
            }

        assertTrue(error.message.orEmpty().isNotBlank())
    }

    @Test fun `resolveReducedCitations flattens and deduplicates sources across children`() {
        val child0 = Summary(listOf(SummarySegment("A.", listOf(Rows(1, 2), Rows(5, 5)))))
        val child1 = Summary(listOf(SummarySegment("B.", listOf(Rows(5, 5), Rows(8, 9)))))
        val combined = Summary(listOf(SummarySegment("Both.", listOf(Claim(0, 0), Claim(1, 0)))))

        val resolved = resolveReducedCitations(combined, listOf(child0, child1))

        assertEquals(listOf(Rows(1, 2), Rows(5, 5), Rows(8, 9)), resolved.segments.single().sources)
    }
}

package dev.insight.review.atoms

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.llm.FinishReason
import dev.insight.llm.LlmContextLimitException
import dev.insight.review.Summary
import dev.insight.review.SummarySource.Rows
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomSummarizerTest {
    private val single = AtomUnit.of(listOf(testAtom("a", 1)))
    private val merged = AtomUnit.of(listOf(testAtom("b", 10), testAtom("c", 20)))

    private fun units(request: CompletionRequest): List<JsonObject> =
        JsonParser
            .parseString(request.messages.last().content)
            .asJsonObject["units"]
            .asJsonArray
            .map { it.asJsonObject }

    /** Answers every unit with one sentence citing the first evidence row it was shown. */
    private fun citeFirstRow(request: CompletionRequest): Completion {
        val answers =
            units(request).joinToString(",") { unit ->
                val row =
                    unit["parts"]
                        .asJsonArray[0]
                        .asJsonObject["evidence"]
                        .asString
                        .substringBefore('|')
                """{"id":${unit["id"].asInt},"sentences":[{"text":"Does unit ${unit["id"].asInt}","rows":["$row"]}]}"""
            }
        return Completion("""{"summaries":[$answers]}""")
    }

    @Test fun `citations outside the evidence are dropped and ranges skip gaps`() =
        runBlockingWithTimeout {
            val saved = mutableListOf<Map<String, Summary>>()
            val run =
                AtomSummarizer({
                    Completion(
                        """{"summaries":[
                        {"id":1,"sentences":[{"text":"Validates input.","rows":["2-3","99"]},{"text":"Invented","rows":["99"]}]},
                        {"id":2,"sentences":[{"text":"Shares a cache","rows":["[12-22]"]}]}]}""",
                    )
                }).summarize(listOf(single, merged)) { saved += it }

            assertEquals(emptyList<String>(), run.failed)
            assertEquals(1, run.requests)
            val all = saved.single()
            assertEquals("Validates input.", all.getValue(single.id).text)
            assertEquals(
                listOf(Rows(2, 3)),
                all
                    .getValue(single.id)
                    .segments
                    .single()
                    .sources,
            )
            assertEquals("Shares a cache.", all.getValue(merged.id).text)
            assertEquals(
                listOf(Rows(12, 14), Rows(20, 22)),
                all
                    .getValue(merged.id)
                    .segments
                    .single()
                    .sources,
            )
        }

    @Test fun `a unit without valid citations is asked again with the reason`() =
        runBlockingWithTimeout {
            val requests = mutableListOf<CompletionRequest>()
            val run =
                AtomSummarizer({ request ->
                    requests += request
                    if (requests.size == 1) {
                        Completion(
                            """{"summaries":[{"id":1,"sentences":[{"text":"Wrong.","rows":["40"]}]},{"id":2,"sentences":[{"text":"Ok.","rows":["10"]}]}]}""",
                        )
                    } else {
                        citeFirstRow(request)
                    }
                }).summarize(listOf(single, merged)) {}

            assertEquals(2, requests.size)
            val retried = units(requests[1]).single()
            assertTrue(retried["previous_answer_rejected"].asString.contains("cites 40"))
            assertEquals(emptyList<String>(), run.failed)
            assertNull(run.error)
        }

    @Test fun `gives up after the attempts`() =
        runBlockingWithTimeout {
            var calls = 0
            val run =
                AtomSummarizer({
                    calls++
                    Completion("""{"summaries":[{"id":1,"sentences":[{"text":"Wrong.","rows":["40"]}]}]}""")
                }, AtomSummaryOptions(attempts = 2)).summarize(listOf(single)) {}
            assertEquals(2, calls)
            assertEquals(listOf(single.id), run.failed)
            assertNotNull(run.error)
            assertTrue(run.error!!.contains("cites 40"))
        }

    @Test fun `missing id failures report feedback after attempts run out`() =
        runBlockingWithTimeout {
            var calls = 0
            val run =
                AtomSummarizer({
                    calls++
                    Completion("""{"summaries":[]}""")
                }, AtomSummaryOptions(attempts = 2)).summarize(listOf(single)) {}
            assertEquals(2, calls)
            assertEquals(listOf(single.id), run.failed)
            assertNotNull(run.error)
            assertTrue(run.error!!.contains("required_output_id"))
        }

    @Test fun `request estimator accounts for both unit count and batch character cap`() {
        assertEquals(0, estimateAtomSummaryRequests(emptyList()))
        assertEquals(0, estimateUnitSummaryRequests(emptyList()))

        val small = (0 until 25).map { testAtom("s$it", it * 10 + 1, lines = 1) }
        assertEquals(3, estimateAtomSummaryRequests(small))

        val largeLine = "x".repeat(5_800)
        val largeAtoms =
            (0 until 1_200).map { i ->
                ReviewAtom("A.kt#l$i", "A.kt", AtomKind.DECLARATION, "l$i", 1..1, largeLine)
            }
        assertEquals(600, estimateAtomSummaryRequests(largeAtoms))
        assertEquals(600, estimateUnitSummaryRequests(largeAtoms.map { AtomUnit.of(listOf(it)) }))
    }

    @Test fun `each batch is saved as it arrives`() =
        runBlockingWithTimeout {
            val units = (0 until 3).map { AtomUnit.of(listOf(testAtom("u$it", it * 10 + 1))) }
            val saved = mutableListOf<Set<String>>()
            val progress = mutableListOf<Int>()
            AtomSummarizer(::citeFirstRow, AtomSummaryOptions(unitsPerRequest = 1, concurrency = 1))
                .summarize(units, { done, _ -> progress += done }) { saved += it.keys }
            assertEquals(units.map { setOf(it.id) }, saved)
            assertEquals(listOf(0, 1, 2, 3), progress)
        }

    @Test fun `truncated batches are halved`() =
        runBlockingWithTimeout {
            val units = (0 until 4).map { AtomUnit.of(listOf(testAtom("u$it", it * 10 + 1))) }
            val sizes = mutableListOf<Int>()
            val saved = mutableListOf<Set<String>>()
            AtomSummarizer({ request ->
                val count = units(request).size
                sizes += count
                if (count > 1) Completion("{\"summaries\":[", finishReason = FinishReason.TRUNCATED) else citeFirstRow(request)
            }, AtomSummaryOptions(concurrency = 1)).summarize(units) { saved += it.keys }
            assertEquals(listOf(4, 2, 1, 1, 2, 1, 1), sizes)
            assertEquals(4, saved.size)
        }

    @Test fun `context limit ends the run`() {
        assertThrows(LlmContextLimitException::class.java) {
            runBlockingWithTimeout {
                AtomSummarizer({ throw LlmContextLimitException("full") }).summarize(listOf(single)) {}
            }
        }
    }

    @Test fun `workflow reuses unchanged summaries and writes the rest`() =
        runBlockingWithTimeout {
            val atoms = listOf(testAtom("a", 1), testAtom("b", 10))
            val first = AtomSummaryWorkflow(::citeFirstRow, null).run(atoms)
            assertTrue(first.document.summaries.complete)

            val shifted = listOf(testAtom("a", 3), testAtom("b2", 12))
            var calls = 0
            val saves = mutableListOf<Int>()
            val second =
                AtomSummaryWorkflow({
                    calls++
                    citeFirstRow(it)
                }, null).run(shifted, first.document.summaries, save = { saves += it.count })
            assertEquals(1, calls)
            assertEquals(listOf(1, 2), saves)
            val document = second.document
            assertEquals(
                listOf(Rows(3, 3)),
                document.summaries
                    .summary("A.kt#a")!!
                    .segments
                    .single()
                    .sources,
            )
            val evidence = document.evidence("A.kt#b2", 0)!!
            assertEquals("A.kt", evidence.path)
            assertEquals(listOf(12..12), evidence.rows)
            assertEquals("b2 line 0", evidence.text)
            assertEquals(listOf("A.kt#a", "A.kt#b2"), document.file("A.kt")!!.entries.map { it.unit.id })
            assertEquals("A.kt#b2", document.unitAt("A.kt", 14)!!.id)
        }

    @Test fun `duplicate response IDs are rejected even when one entry has invalid citations`() =
        runBlockingWithTimeout {
            val invalidFirst =
                JsonParser.parseString(
                    """{"summaries":[
                    {"id":1,"sentences":[{"text":"Wrong.","rows":["99"]}]},
                    {"id":1,"sentences":[{"text":"Valid.","rows":["1"]}]}]}""",
                ).asJsonObject
            val decodedInvalidFirst = decodeAtomSummaries(invalidFirst, listOf(single to 5))
            assertTrue(decodedInvalidFirst.summaries.isEmpty())
            assertTrue(decodedInvalidFirst.problems[1]!!.contains("answered more than once"))

            val validFirst =
                JsonParser.parseString(
                    """{"summaries":[
                    {"id":1,"sentences":[{"text":"Valid.","rows":["1"]}]},
                    {"id":1,"sentences":[{"text":"Wrong.","rows":["99"]}]}]}""",
                ).asJsonObject
            val decodedValidFirst = decodeAtomSummaries(validFirst, listOf(single to 5))
            assertTrue(decodedValidFirst.summaries.isEmpty())
            assertTrue(decodedValidFirst.problems[1]!!.contains("answered more than once"))
        }
}

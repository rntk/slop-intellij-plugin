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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomSummarizerTest {
    private val single = AtomUnit.of(listOf(testAtom("a", 1)))
    private val merged = AtomUnit.of(listOf(testAtom("b", 10), testAtom("c", 20)))

    private fun units(request: CompletionRequest): Map<String, JsonObject> =
        JsonParser
            .parseString(request.messages.last().content)
            .asJsonObject["units"]
            .asJsonObject
            .entrySet()
            .associate { it.key to it.value.asJsonObject }

    /** Answers every unit with one sentence citing the first evidence row it was shown. */
    private fun citeFirstRow(request: CompletionRequest): Completion {
        val answers =
            units(request).entries.joinToString(",") { (key, unit) ->
                val row =
                    unit["parts"]
                        .asJsonArray[0]
                        .asJsonObject["evidence"]
                        .asString
                        .substringBefore('|')
                        .toInt()
                """"$key":[{"text":"Does unit $key","from":$row,"to":$row}]"""
            }
        return Completion("""{$answers}""")
    }

    @Test fun `citations outside the evidence are dropped and ranges skip gaps`() =
        runBlockingWithTimeout {
            val saved = mutableListOf<Map<String, Summary>>()
            val run =
                AtomSummarizer({
                    Completion(
                        """{
                        "u1":[{"text":"Validates input.","from":2,"to":3},{"text":"Invented","from":99,"to":99}],
                        "u2":[{"text":"Shares a cache","from":12,"to":22}]}""",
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
                            """{"u1":[{"text":"Wrong.","from":40,"to":40}],"u2":[{"text":"Ok.","from":10,"to":10}]}""",
                        )
                    } else {
                        citeFirstRow(request)
                    }
                }).summarize(listOf(single, merged)) {}

            assertEquals(2, requests.size)
            val retried = units(requests[1]).getValue("u1")
            assertTrue(retried["previous_answer_rejected"].asString.contains("cites 40-40"))
            assertEquals(emptyList<String>(), run.failed)
            assertNull(run.error)
        }

    @Test fun `gives up after the attempts`() =
        runBlockingWithTimeout {
            var calls = 0
            val run =
                AtomSummarizer({
                    calls++
                    Completion("""{"u1":[{"text":"Wrong.","from":40,"to":40}]}""")
                }, AtomSummaryOptions(attempts = 2)).summarize(listOf(single)) {}
            assertEquals(2, calls)
            assertEquals(listOf(single.id), run.failed)
            assertNotNull(run.error)
            assertTrue(run.error!!.contains("cites 40-40"))
        }

    @Test fun `missing key failures report feedback after attempts run out`() =
        runBlockingWithTimeout {
            var calls = 0
            val run =
                AtomSummarizer({
                    calls++
                    Completion("""{}""")
                }, AtomSummaryOptions(attempts = 2)).summarize(listOf(single)) {}
            assertEquals(2, calls)
            assertEquals(listOf(single.id), run.failed)
            assertNotNull(run.error)
            assertTrue(run.error!!.contains("no summary for this unit"))
        }

    @Test fun `request estimator accounts for unit count, batch character cap, and diff vs code partitioning`() {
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

        val diffAtom = ReviewAtom("A.kt#1", "A.kt", AtomKind.HUNK, "Hunk 1", 1..2, "@@ -1 +1 @@\n+line", header = "@@ -1 +1 @@")
        val codeAtom = testAtom("fn", 1, lines = 2)
        assertEquals(2, estimateAtomSummaryRequests(listOf(diffAtom, codeAtom)))
        assertEquals(2, estimateUnitSummaryRequests(listOf(AtomUnit.of(listOf(diffAtom)), AtomUnit.of(listOf(codeAtom)))))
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
                if (count > 1) Completion("""{"u1":[""", finishReason = FinishReason.TRUNCATED) else citeFirstRow(request)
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

    @Test fun `diff and code units use separate batches and prompts`() =
        runBlockingWithTimeout {
            val diffUnit =
                AtomUnit.of(
                    listOf(
                        ReviewAtom(
                            id = "A.kt#1",
                            path = "A.kt",
                            kind = AtomKind.HUNK,
                            label = "foo",
                            rows = 1..3,
                            text = "@@ -1,2 +1,2 @@\n context\n+added",
                            header = "@@ -1,2 +1,2 @@",
                        ),
                    ),
                )
            val codeUnit = single
            val requests = mutableListOf<CompletionRequest>()
            val run =
                AtomSummarizer({ request ->
                    requests += request
                    citeFirstRow(request)
                }, AtomSummaryOptions(concurrency = 1)).summarize(listOf(codeUnit, diffUnit)) {}

            assertEquals(emptyList<String>(), run.failed)
            assertEquals(2, requests.size)

            val diffRequest = requests.first { it.messages.first().content == ATOM_SUMMARY_DIFF_SYSTEM }
            val codeRequest = requests.first { it.messages.first().content == ATOM_SUMMARY_CODE_SYSTEM }

            val diffItem = units(diffRequest).getValue("u1")
            assertFalse(diffItem.has("kind"))
            assertFalse(diffItem.has("id"))
            val diffPart = diffItem["parts"].asJsonArray[0].asJsonObject
            assertEquals("foo", diffPart["section"].asString)
            assertFalse(diffPart.has("hunk_header"))
            assertEquals("2| context\n3|+added", diffPart["evidence"].asString)

            val codeItem = units(codeRequest).getValue("u1")
            assertFalse(codeItem.has("kind"))
            val codePart = codeItem["parts"].asJsonArray[0].asJsonObject
            assertEquals("a", codePart["name"].asString)
        }

    @Test fun `diff hunk header line is excluded from shown evidence and schema minimum`() =
        runBlockingWithTimeout {
            val diffUnit =
                AtomUnit.of(
                    listOf(
                        ReviewAtom(
                            id = "A.kt#1",
                            path = "A.kt",
                            kind = AtomKind.HUNK,
                            label = "Hunk 1",
                            rows = 10..13,
                            text = "@@ -10,3 +10,4 @@\n ctx\n+new\n ctx2",
                            header = "@@ -10,3 +10,4 @@",
                        ),
                    ),
                )
            val requests = mutableListOf<CompletionRequest>()
            AtomSummarizer({ request ->
                requests += request
                citeFirstRow(request)
            }).summarize(listOf(diffUnit)) {}

            val request = requests.single()
            val evidence =
                units(request)
                    .getValue("u1")["parts"]
                    .asJsonArray[0]
                    .asJsonObject["evidence"]
                    .asString
            assertEquals("11| ctx\n12|+new\n13| ctx2", evidence)

            val sentenceProps =
                request.responseFormat!!
                    .getAsJsonObject("json_schema")
                    .getAsJsonObject("schema")
                    .getAsJsonObject("properties")
                    .getAsJsonObject("u1")
                    .getAsJsonObject("items")
                    .getAsJsonObject("properties")
            assertEquals(11, sentenceProps.getAsJsonObject("from")["minimum"].asInt)
            assertEquals(13, sentenceProps.getAsJsonObject("from")["maximum"].asInt)
            assertEquals(11, sentenceProps.getAsJsonObject("to")["minimum"].asInt)
            assertEquals(13, sentenceProps.getAsJsonObject("to")["maximum"].asInt)
        }

    @Test fun `diff citations are narrowed to changed rows when present and kept when context-only`() {
        val hunk =
            AtomUnit.of(
                listOf(
                    ReviewAtom(
                        id = "A.kt#1",
                        path = "A.kt",
                        kind = AtomKind.HUNK,
                        label = "Hunk 1",
                        rows = 1..6,
                        text = "@@ -1,4 +1,4 @@\n ctx1\n+added\n ctx2\n-removed\n ctx3",
                        header = "@@ -1,4 +1,4 @@",
                    ),
                ),
            )
        val answer =
            JsonParser.parseString(
                """{"u1":[
                {"text":"Updates logic.","from":2,"to":6},
                {"text":"Context detail.","from":2,"to":2}]}""",
            ).asJsonObject
        val decoded = decodeAtomSummaries(answer, listOf("u1" to (hunk to 2..6)))
        val summary = decoded.summaries.getValue("u1")
        assertEquals(listOf(Rows(3, 5)), summary.segments[0].sources)
        assertEquals(listOf(Rows(2, 2)), summary.segments[1].sources)
    }

    @Test fun `reversed and partially overlapping ranges are normalized and clipped deterministically`() {
        val unit = AtomUnit.of(listOf(testAtom("a", 10))) // rows 10..14
        val answer =
            JsonParser.parseString(
                """{"u1":[
                {"text":"Reversed.","from":14,"to":12},
                {"text":"Left overlap.","from":8,"to":12},
                {"text":"Right overlap.","from":13,"to":99},
                {"text":"Disjoint.","from":90,"to":99}]}""",
            ).asJsonObject
        val decoded = decodeAtomSummaries(answer, listOf("u1" to (unit to 10..14)))
        val summary = decoded.summaries.getValue("u1")
        assertEquals(3, summary.segments.size)
        assertEquals(listOf(Rows(12, 14)), summary.segments[0].sources)
        assertEquals(listOf(Rows(10, 12)), summary.segments[1].sources)
        assertEquals(listOf(Rows(13, 14)), summary.segments[2].sources)
    }

    @Test fun `single-sentence summary without line bounds defaults to shown rows`() {
        val codeUnit = AtomUnit.of(listOf(testAtom("a", 10))) // rows 10..14
        val diffUnit =
            AtomUnit.of(
                listOf(
                    ReviewAtom(
                        id = "A.kt#1",
                        path = "A.kt",
                        kind = AtomKind.HUNK,
                        label = "Hunk 1",
                        rows = 1..4,
                        text = "@@ -1,3 +1,3 @@\n ctx\n+added\n ctx2",
                        header = "@@ -1,3 +1,3 @@",
                    ),
                ),
            )
        val decoded =
            decodeAtomSummaries(
                JsonParser.parseString(
                    """{
                    "u1":[{"text":"Initializes cache."}],
                    "u2":[{"text":"Adds null check."}],
                    "u3":[{"text":"First."},{"text":"Second."}]}""",
                ).asJsonObject,
                listOf(
                    "u1" to (codeUnit to 10..14),
                    "u2" to (diffUnit to 2..4),
                    "u3" to (codeUnit to 10..14),
                ),
            )
        assertEquals(listOf(Rows(10, 14)), decoded.summaries.getValue("u1").segments.single().sources)
        assertEquals(listOf(Rows(3, 3)), decoded.summaries.getValue("u2").segments.single().sources)
        assertNull(decoded.summaries["u3"])
        assertTrue(decoded.problems.getValue("u3").contains("cites nothing"))
    }

    private fun hunk(
        name: String,
        first: Int,
        text: String,
    ) = ReviewAtom(
        id = "A.kt#$name",
        path = "A.kt",
        kind = AtomKind.HUNK,
        label = name,
        rows = first until first + text.split('\n').size,
        text = text,
        header = text.substringBefore('\n'),
    )

    @Test fun `stripped header of a second merged hunk is never cited`() {
        val unit =
            AtomUnit.of(
                listOf(
                    hunk("h1", 1, "@@ -1,3 +1,3 @@\n ctx\n+a\n ctx2"),
                    hunk("h2", 5, "@@ -9,3 +9,3 @@\n ctx\n-b\n ctx3"),
                ),
            )
        val decoded =
            decodeAtomSummaries(
                JsonParser
                    .parseString(
                        """{"u1":[{"text":"Header only.","from":5,"to":5},{"text":"Real.","from":3,"to":3}],
                        "u2":[{"text":"Everything.","from":2,"to":8},{"text":"Header again.","from":5,"to":5}],
                        "u3":[{"text":"Whole unit."}]}""",
                    ).asJsonObject,
                listOf("u1" to (unit to 2..8), "u2" to (unit to 2..8), "u3" to (unit to 2..8)),
            )
        val first = decoded.summaries.getValue("u1")
        assertEquals(1, first.segments.size)
        assertEquals(listOf(Rows(3, 3)), first.segments.single().sources)
        val second = decoded.summaries.getValue("u2")
        assertEquals(1, second.segments.size)
        assertEquals(listOf(Rows(3, 3), Rows(7, 7)), second.segments.single().sources)
        assertEquals(listOf(Rows(3, 3), Rows(7, 7)), decoded.summaries.getValue("u3").segments.single().sources)
    }

    @Test fun `malformed bounds reject the citation instead of defaulting`() {
        val unit = AtomUnit.of(listOf(testAtom("a", 10))) // rows 10..14
        val decoded =
            decodeAtomSummaries(
                JsonParser
                    .parseString(
                        """{"u1":[{"text":"X.","from":"unknown","to":1.5}],
                        "u2":[{"text":"Y.","from":12,"to":{"x":1}}],
                        "u3":[{"text":"Z.","from":null}]}""",
                    ).asJsonObject,
                listOf("u1" to (unit to 10..14), "u2" to (unit to 10..14), "u3" to (unit to 10..14)),
            )
        assertNull(decoded.summaries["u1"])
        assertTrue(decoded.problems.getValue("u1").contains("non-integer"))
        assertNull(decoded.summaries["u2"])
        assertEquals(listOf(Rows(10, 14)), decoded.summaries.getValue("u3").segments.single().sources)
    }

    @Test fun `retry feedback does not name batch-local keys`() =
        runBlockingWithTimeout {
            val seen = mutableListOf<Map<String, JsonObject>>()
            val run =
                AtomSummarizer({ request ->
                    seen += units(request)
                    if (seen.size == 1) Completion("""{"u1":[{"text":"Ok.","from":1,"to":1}]}""") else citeFirstRow(request)
                }).summarize(listOf(single, merged)) {}
            assertEquals(emptyList<String>(), run.failed)
            assertEquals(2, seen.size)
            val retried = seen[1].getValue("u1")
            val reason = retried["previous_answer_rejected"].asString
            assertFalse(reason.contains("u2"))
            assertEquals(setOf("u1"), seen[1].keys)
        }

    @Test fun `schema enforces unit keys, additionalProperties false, and per-unit bounds`() =
        runBlockingWithTimeout {
            val requests = mutableListOf<CompletionRequest>()
            val second = AtomUnit.of(listOf(testAtom("b", 10, lines = 11))) // 10..20
            AtomSummarizer({ request ->
                requests += request
                citeFirstRow(request)
            }).summarize(listOf(single, second)) {}

            val schema =
                requests.single().responseFormat!!
                    .getAsJsonObject("json_schema")
                    .getAsJsonObject("schema")
            assertFalse(schema["additionalProperties"].asBoolean)
            assertEquals(listOf("u1", "u2"), schema.getAsJsonArray("required").map { it.asString })

            val props = schema.getAsJsonObject("properties")
            val u1Array = props.getAsJsonObject("u1")
            assertEquals(1, u1Array["minItems"].asInt)
            assertEquals(2, u1Array["maxItems"].asInt)
            val u1Sentence = u1Array.getAsJsonObject("items")
            assertFalse(u1Sentence["additionalProperties"].asBoolean)
            val u1Props = u1Sentence.getAsJsonObject("properties")
            assertEquals(1, u1Props.getAsJsonObject("from")["minimum"].asInt)
            assertEquals(5, u1Props.getAsJsonObject("from")["maximum"].asInt)

            val u2Props = props.getAsJsonObject("u2").getAsJsonObject("items").getAsJsonObject("properties")
            assertEquals(10, u2Props.getAsJsonObject("from")["minimum"].asInt)
            assertEquals(20, u2Props.getAsJsonObject("to")["maximum"].asInt)
        }
}

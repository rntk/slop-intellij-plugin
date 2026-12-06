package dev.insight.review

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.review.SummarySource.Claim
import dev.insight.review.SummarySource.Rows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewSummaryCodecTest {
    private fun decode(json: String) =
        ReviewSummaryCodec.decode(
            JsonParser.parseString(json).asJsonObject,
            listOf(ReviewSummaryCodec.Citations.Lines(1..138)),
        )

    @Test fun `offsets reversed ranges and mixed invalid citations are rejected instead of clipped`() {
        for (sources in listOf("\"35-5982\"", "\"3-2\"", "\"1\",\"999\"", "\"999999999999999999999\"")) {
            val decoded = decode("""{"summaries":[{"id":1,"segments":[{"text":"Removes tests.","from":[$sources]}]}]}""")
            assertTrue(sources, decoded.summaries.isEmpty())
            assertTrue(sources, decoded.problems.getValue(1).contains("Invalid citations"))
        }
    }

    @Test fun `bare leaf output explains the missing envelope`() {
        val decoded = decode("""{"id":1,"segments":[{"text":"Adds retries.","from":["1"]}]}""")
        assertTrue(decoded.summaries.isEmpty())
        assertTrue(decoded.problems.getValue(1).contains("Missing summaries array"))
    }

    @Test fun `children returned as nodes reject the answer even when the first id is valid`() {
        val decoded =
            decode(
                """{"summaries":[{"id":1,"segments":[{"text":"Parent.","from":["1"]}]},
            {"id":2,"segments":[{"text":"Child.","from":["1"]}]}]}""",
            )
        assertTrue(decoded.summaries.isEmpty())
        assertTrue(decoded.problems.getValue(1).contains("children are evidence"))
        val schema = ReviewSummaryCodec.schema(1).getAsJsonObject("properties").getAsJsonObject("summaries")
        assertEquals(1, schema["minItems"].asInt)
        assertEquals(1, schema["maxItems"].asInt)
        assertEquals(
            "[1]",
            schema
                .getAsJsonObject("items")
                .getAsJsonObject("properties")
                .getAsJsonObject("id")["enum"]
                .toString(),
        )
    }

    @Test fun `decoding keeps valid citations and rejects unknown duplicate empty and uncited entries with reasons`() {
        val answer =
            JsonParser
                .parseString(
                    """{"summaries":[
            {"id":1,"segments":[{"text":"Adds retries","from":["3"]},{"text":"and","from":[]},{"text":"logs.","from":["2-3"]}]},
            {"id":2,"segments":[{"text":"a","from":["1"]}]},{"id":2,"segments":[{"text":"b","from":["1"]}]},
            {"id":3,"segments":[{"text":" ","from":["1"]}]},
            {"id":4,"segments":[{"text":"Cites nothing it may.","from":["99"]}]},
            {"id":5,"segments":[{"text":"Condenses","from":["C1.S2","C2","[C1.S1]"]}]},
            {"id":6,"segments":[{"text":"Adds retries","from":["1"]},{"text":", while it also caches every response.","from":[]}]},
            {"id":7,"segments":[{"text":" and ","from":[]},{"text":" so that ","from":[]}]}]}""",
                ).asJsonObject
        val lines = ReviewSummaryCodec.Citations.Lines(1..4)
        val children = ReviewSummaryCodec.Citations.Children(listOf(listOf(0, 1), listOf(0), emptyList()))
        val decoded = ReviewSummaryCodec.decode(answer, listOf(lines, lines, lines, lines, children, lines, lines))
        assertEquals(setOf(1, 5), decoded.summaries.keys)
        // Words of adjacent segments are kept apart and citations retain their evidence rows.
        val one = decoded.summaries.getValue(1)
        assertEquals("Adds retries and logs.", one.text)
        assertEquals(listOf(listOf(Rows(3, 3)), emptyList(), listOf(Rows(2, 3))), one.segments.map { it.sources })
        assertEquals(
            listOf(Claim(0, 1), Claim(1, 0), Claim(0, 0)),
            decoded.summaries
                .getValue(5)
                .segments
                .single()
                .sources,
        )
        // One valid citation does not admit another, uncited claim; each rejection says what to fix.
        assertEquals(setOf(2, 4, 6, 7), decoded.problems.keys)
        assertTrue(decoded.problems.getValue(2).contains("more than once"))
        assertTrue(decoded.problems.getValue(4).contains("\"Cites nothing it may.\" cites 99, which are not lines of this node's evidence"))
        assertTrue(decoded.problems.getValue(6).contains("\", while it also caches every response.\" cites nothing"))
        assertTrue(decoded.problems.getValue(7).contains("no segment cites anything"))
        // A leaf without evidence lines may cite nothing.
        val empty =
            ReviewSummaryCodec.decode(
                JsonParser.parseString("""{"summaries":[{"id":1,"segments":[{"text":"Binary.","from":[]}]}]}""").asJsonObject,
                listOf(ReviewSummaryCodec.Citations.Lines(IntRange.EMPTY)),
            )
        assertEquals("Binary.", empty.summaries.getValue(1).text)
    }

    @Test fun `connectors are a few words that end no sentence`() {
        listOf(" and ", ", while ", "; it also ", " so that ").forEach { assertTrue(it, ReviewSummaryCodec.connector(it)) }
        listOf("Removes dead code.", "Deletes stored data", "Adds retries", " caches every response on disk", "Done!").forEach {
            assertFalse(it, ReviewSummaryCodec.connector(it))
        }
    }

    private fun decode(
        text: String,
        citation: String,
        includeClaim: Boolean = true,
    ): ReviewSummaryCodec.Decoded {
        fun segment(
            value: String,
            vararg sources: String,
        ) = JsonObject().apply {
            addProperty("text", value)
            add("from", JsonArray().apply { sources.forEach { add(it) } })
        }
        val answer =
            JsonObject().apply {
                add(
                    "summaries",
                    JsonArray().apply {
                        add(
                            JsonObject().apply {
                                addProperty("id", 1)
                                add(
                                    "segments",
                                    JsonArray().apply {
                                        if (includeClaim) add(segment("Adds retries", citation))
                                        add(segment(text))
                                    },
                                )
                            },
                        )
                    },
                )
            }
        val allowed =
            if (citation == "1.1") {
                ReviewSummaryCodec.Citations.Children(listOf(listOf(0)))
            } else {
                ReviewSummaryCodec.Citations.Lines(1..3)
            }
        return ReviewSummaryCodec.decode(answer, listOf(allowed))
    }

    @Test fun `uncited punctuation preserves cited leaf and parent summaries`() {
        for (citation in listOf("1-2", "1.1")) {
            for (punctuation in listOf(".", ", ", "; ", "!", "?", " … ", " — ", " \t ")) {
                val decoded = decode(punctuation, citation)
                assertEquals(punctuation, emptyMap<Int, String>(), decoded.problems)
                val summary = decoded.summaries.getValue(1)
                assertEquals(("Adds retries" + punctuation).trimEnd(), summary.text)
                val source = if (citation == "1.1") SummarySource.Claim(0, 0) else SummarySource.Rows(1, 2)
                assertEquals(listOf(source), summary.segments.first().sources)
                assertEquals(listOf(0), summary.claims)
                assertTrue(summary.segments.drop(1).all { it.sources.isEmpty() })
            }
        }
    }

    @Test fun `punctuation exception does not admit uncited claims or summaries without citations`() {
        for (text in listOf("Improves speed.", "42.", "é.", "and.")) {
            val decoded = decode(text, "1-2")
            assertTrue(text, decoded.summaries.isEmpty())
            assertTrue(text, decoded.problems.containsKey(1))
        }
        val punctuationOnly = decode(".", "1-2", includeClaim = false)
        assertTrue(punctuationOnly.summaries.isEmpty())
        assertTrue(punctuationOnly.problems.getValue(1).contains("no segment cites anything"))
    }
}

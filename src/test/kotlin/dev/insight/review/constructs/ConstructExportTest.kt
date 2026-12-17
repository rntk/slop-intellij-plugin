package dev.insight.review.constructs

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConstructExportTest {
    private val fileA =
        FileConstructs(
            path = "src/alpha/Service.kt",
            absolutePath = "/repo/src/alpha/Service.kt",
            ranges =
                listOf(
                    ConstructRange(10, 18, ConstructKind.TRY_CATCH, "try / catch", "swallows IOException", inDiff = true),
                    ConstructRange(42, 42, ConstructKind.ASSERTION, "require(...)", ""),
                ),
        )

    private val fileB =
        FileConstructs(
            path = "src/beta/Worker.kt",
            absolutePath = "",
            ranges =
                listOf(
                    ConstructRange(
                        5,
                        7,
                        ConstructKind.THROW_RAISE,
                        "throw",
                        "rethrows raw exception",
                        side = ConstructSide.BEFORE,
                    ),
                ),
        )

    private fun sampleEntries(): List<ConstructExportEntry> =
        listOf(
            ConstructExportEntry(fileA, fileA.ranges[0], score = 0.92),
            ConstructExportEntry(fileA, fileA.ranges[1], score = 0.45),
            ConstructExportEntry(fileB, fileB.ranges[0], score = 0.81),
        )

    @Test fun `formatConstructLineRef formats single-line and multi-line ranges`() {
        assertEquals("src/alpha/Service.kt:10-18", formatConstructLineRef(fileA.path, fileA.ranges[0]))
        assertEquals("src/alpha/Service.kt:42", formatConstructLineRef(fileA.path, fileA.ranges[1]))
    }

    @Test fun `suggestedExportFileName returns default and slugified topic names`() {
        assertEquals("construct-locations.md", suggestedExportFileName(ConstructExportFormat.MARKDOWN))
        assertEquals("construct-locations.txt", suggestedExportFileName(ConstructExportFormat.PATHS_AND_LINES))
        assertEquals("construct-locations.json", suggestedExportFileName(ConstructExportFormat.JSON))

        assertEquals(
            "construct-log-and-continue-i-o.md",
            suggestedExportFileName(ConstructExportFormat.MARKDOWN, "Log and continue > I/O"),
        )
        assertEquals(
            "construct-locations.json",
            suggestedExportFileName(ConstructExportFormat.JSON, "   ///   "),
        )
    }

    @Test fun `PATHS_AND_LINES preserves order, marks removed side, and handles empty`() {
        assertEquals("", formatConstructExport(emptyList(), ConstructExportFormat.PATHS_AND_LINES))

        val out = formatConstructExport(sampleEntries(), ConstructExportFormat.PATHS_AND_LINES)
        assertEquals(
            """
            src/alpha/Service.kt:10-18
            src/alpha/Service.kt:42
            src/beta/Worker.kt:5-7 (removed)
            """.trimIndent(),
            out,
        )
    }

    @Test fun `MARKDOWN groups by file and renders metadata and optional tags`() {
        val out =
            formatConstructExport(
                sampleEntries(),
                ConstructExportFormat.MARKDOWN,
                ConstructExportContext(
                    kinds = setOf(ConstructKind.TRY_CATCH, ConstructKind.LOOP),
                    changedOnly = true,
                    isDiff = true,
                    ignorePatterns = listOf("test/", "*Test.kt"),
                    topicLabel = "Swallowed > I/O",
                ),
            )
        val expected =
            """
            # Construct locations — Swallowed > I/O (3 occurrences in 2 files)

            - Kinds: Try / Catch, Loop
            - Scope: Changed lines only
            - Ignored: `test/`, `*Test.kt`

            ## src/alpha/Service.kt
            - `src/alpha/Service.kt:10-18` [try / catch] (92%) [diff] — swallows IOException
            - `src/alpha/Service.kt:42` [require(...)] (45%)

            ## src/beta/Worker.kt
            - `src/beta/Worker.kt:5-7` [throw] (81%) (removed) — rethrows raw exception
            """.trimIndent()
        assertEquals(expected, out)
    }

    @Test fun `MARKDOWN renders flat numbered list when ranked by score and handles empty list`() {
        val rankedEntries =
            listOf(
                ConstructExportEntry(fileA, fileA.ranges[0], score = 0.92),
                ConstructExportEntry(fileB, fileB.ranges[0], score = 0.81),
            )
        val out =
            formatConstructExport(
                rankedEntries,
                ConstructExportFormat.MARKDOWN,
                ConstructExportContext(
                    isDiff = true,
                    question = "Is the exception ignored?",
                    thresholdPercent = 70,
                    rankedByScore = true,
                ),
            )
        val expected =
            """
            # Construct locations (2 occurrences in 2 files)

            - Question: "Is the exception ignored?" (threshold ≥ 70%, ranked by score)

            1. `src/alpha/Service.kt:10-18` (92%) [try / catch] [diff] — swallows IOException
            2. `src/beta/Worker.kt:5-7` (81%) [throw] (removed) — rethrows raw exception
            """.trimIndent()
        assertEquals(expected, out)

        val emptyOut =
            formatConstructExport(
                emptyList(),
                ConstructExportFormat.MARKDOWN,
                ConstructExportContext(kinds = setOf(ConstructKind.TRY_CATCH)),
            )
        assertEquals(
            "# Construct locations (0 occurrences in 0 files)\n\n- Kinds: Try / Catch",
            emptyOut,
        )
    }

    @Test fun `JSON includes counts, filters, topic, and per-occurrence fields`() {
        val json =
            formatConstructExport(
                sampleEntries(),
                ConstructExportFormat.JSON,
                ConstructExportContext(
                    kinds = setOf(ConstructKind.TRY_CATCH, ConstructKind.LOOP),
                    changedOnly = true,
                    isDiff = true,
                    ignorePatterns = listOf("test/"),
                    question = "Is it ignored?",
                    thresholdPercent = 70,
                    rankedByScore = true,
                    topicLabel = "Log > I/O",
                ),
            )
        val root = JsonParser.parseString(json).asJsonObject
        assertEquals(3, root["totalOccurrences"].asInt)
        assertEquals(2, root["totalFiles"].asInt)
        assertEquals("Log > I/O", root["topic"].asString)

        val filters = root["filters"].asJsonObject
        assertEquals(listOf("TRY_CATCH", "LOOP"), filters["kinds"].asJsonArray.map { it.asString })
        assertTrue(filters["changedOnly"].asBoolean)
        assertEquals(listOf("test/"), filters["ignorePatterns"].asJsonArray.map { it.asString })
        assertEquals("Is it ignored?", filters["question"].asString)
        assertEquals(70, filters["thresholdPercent"].asInt)
        assertTrue(filters["rankedByScore"].asBoolean)

        val occurrences = root["occurrences"].asJsonArray
        assertEquals(3, occurrences.size())

        val first = occurrences[0].asJsonObject
        assertEquals("src/alpha/Service.kt", first["path"].asString)
        assertEquals("/repo/src/alpha/Service.kt", first["absolutePath"].asString)
        assertEquals(10, first["startLine"].asInt)
        assertEquals(18, first["endLine"].asInt)
        assertEquals("src/alpha/Service.kt:10-18", first["location"].asString)
        assertEquals("TRY_CATCH", first["kind"].asString)
        assertEquals("try / catch", first["label"].asString)
        assertEquals("swallows IOException", first["summary"].asString)
        assertEquals("AFTER", first["side"].asString)
        assertTrue(first["inDiff"].asBoolean)
        assertEquals(0.92, first["score"].asDouble, 1e-6)

        val second = occurrences[1].asJsonObject
        assertFalse(second.has("summary"))
        assertFalse(second["inDiff"].asBoolean)

        val third = occurrences[2].asJsonObject
        assertFalse(third.has("absolutePath"))
        assertEquals("BEFORE", third["side"].asString)

        val bareJson =
            formatConstructExport(
                listOf(ConstructExportEntry(fileB, fileB.ranges[0])),
                ConstructExportFormat.JSON,
            )
        val bareRoot = JsonParser.parseString(bareJson).asJsonObject
        assertFalse(bareRoot.has("topic"))
        assertFalse(bareRoot.has("filters"))
        val bareItem = bareRoot["occurrences"].asJsonArray[0].asJsonObject
        assertFalse(bareItem.has("inDiff"))
        assertFalse(bareItem.has("score"))
    }
}

package dev.insight.codereview

import dev.insight.review.OutlineDeclaration
import dev.insight.review.RadarSymbolKind
import dev.insight.review.RadarSymbols
import dev.insight.review.ReviewTopics
import dev.insight.review.SourceOutline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepTopicsViewLogicTest {
    private val text = "fun a() {\n}\nfun b() {\n}\nfun c() {\n}"

    private fun units() =
        extractDeepTopicUnitsFromOutline(
            "src/A.kt",
            "/p/src/A.kt",
            text,
            SourceOutline(
                listOf("a" to 1..2, "b" to 3..4, "c" to 5..6).map { (name, lines) ->
                    OutlineDeclaration(RadarSymbolKind.FUNCTION, name, lines, 10, RadarSymbols(mapOf(RadarSymbolKind.FUNCTION to 1)))
                },
            ),
        )

    @Test
    fun `stats are empty until a symbol is labelled`() {
        assertTrue(deepTopicStats(null).isEmpty())
        assertTrue(deepTopicStats(ReviewTopics(units())).isEmpty())
    }

    @Test
    fun `stats count distinct topics and classified symbols`() {
        val units = units()
        val topics =
            ReviewTopics(units)
                .assign(units[0].path, "Auth > Session")
                .assign(units[1].path, "Auth > Session")
        val stats = deepTopicStats(topics)
        assertEquals("1", stats[0].value)
        assertEquals("topic", stats[0].label)
        assertEquals("2 / 3", stats[1].value)
        assertEquals("symbols classified", stats[1].label)
        val more = topics.assign(units[2].path, "Auth > Token")
        assertEquals("topics", deepTopicStats(more)[0].label)
    }

    @Test
    fun `status line joins scope with the extraction notice or the status`() {
        assertNull(deepTopicsStatusLine(null, false, null))
        assertNull(deepTopicsStatusLine("  ", false, null))
        assertEquals("Scope · Stopped", deepTopicsStatusLine("Scope", false, "Stopped"))
        assertEquals("Scope · Extracting PSI symbols…", deepTopicsStatusLine("Scope", true, "Stopped"))
        assertEquals("Stopped", deepTopicsStatusLine("", false, "Stopped"))
    }

    @Test
    fun `saved topics fill unlabelled atoms and record reasons`() {
        val units = units()
        val base = ReviewTopics(units).assign(units[0].path, "Auth > Session")
        val reasons = HashMap<String, String>()
        val saved =
            mapOf(
                units[0].path to DeepTopicEntry("a", null, "h", "Other > Topic", "ignored"),
                units[1].path to DeepTopicEntry("b", null, "h", "Auth > Token", "because"),
                units[2].path to DeepTopicEntry("c", null, "h", "x", "invalid topic"),
            )
        val restored = restoreSavedTopics(base, saved, reasons)
        assertEquals("Auth > Session", restored.labels[units[0].path])
        assertEquals("Auth > Token", restored.labels[units[1].path])
        assertNull(restored.labels[units[2].path])
        assertEquals(mapOf(units[1].path to "because"), reasons)
    }

    @Test
    fun `derived topics extend labels and reasons only when present`() {
        val units = units()
        val current = ReviewTopics(units.take(1)).assign(units[0].path, "Auth > Session")
        val reasons = mapOf(units[0].path to "r")
        val same = withDerivedTopics(current, units, reasons, emptyMap())
        assertSame(current, same.first)
        assertSame(reasons, same.second)

        val derived = mapOf(units[1].path to DeepTopicDerivation("Imports > Libs", "uses libs"))
        val (shown, shownReasons) = withDerivedTopics(current, units, reasons, derived)
        assertEquals(units.size, shown.files.size)
        assertEquals("Imports > Libs", shown.labels[units[1].path])
        assertEquals("Auth > Session", shown.labels[units[0].path])
        assertEquals("uses libs", shownReasons[units[1].path])
        assertEquals("r", shownReasons[units[0].path])
    }

    @Test
    fun `imported entries list saved topics of imported files outside the view`() {
        val saved =
            mapOf(
                "/p/src/store/Storage.kt" to
                    DeepTopicFileEntries("src/store/Storage.kt", listOf(DeepTopicEntry("Storage", null, "h", "Data > Store"))),
            )
        val core = DeepTopicsIndexCore(load = { saved[it] }, save = { _, _ -> })
        val file = CodeFile("src/A.kt", "/p/src/A.kt", "import dev.store.Storage\nimport dev.other.Missing\nimport dev.A\nclass A")
        val imports =
            listOf(
                DeepTopicImport("dev.store.Storage", 1..1, DeepTopicImportTarget("/p/src/store/Storage.kt", "Storage")),
                DeepTopicImport("dev.other.Missing", 2..2, DeepTopicImportTarget("/p/src/Missing.kt", "Missing")),
                DeepTopicImport("dev.A", 3..3, DeepTopicImportTarget("/p/src/A.kt", "A")),
                DeepTopicImport("java.util.List", 4..4),
            )
        val importUnits = deepTopicImportUnits(file, imports, emptyList())
        val extraction = DeepTopicExtraction(emptyList(), mapOf("/p/src/A.kt" to emptyList()), emptySet(), importUnits)
        assertEquals(
            mapOf("/p/src/store/Storage.kt" to listOf("Storage" to "Data > Store")),
            importedEntries(core, extraction),
        )
    }

    @Test
    fun `failure and progress messages`() {
        assertEquals("Could not extract symbols: boom", extractionFailureMessage(IllegalStateException("boom")))
        assertEquals("Could not extract symbols: IllegalStateException", extractionFailureMessage(IllegalStateException()))
        assertEquals("The model could not be used: x Check Insight Chat settings.", modelUnusableStatus(RuntimeException("x")))
        assertEquals("Classification failed: RuntimeException", classificationFailedStatus(RuntimeException()))
        assertNull(lastFailureStatus(null))
        assertEquals("Last failure: " + "e".repeat(300), lastFailureStatus("e".repeat(400)))
        assertEquals("Classifying… 2 of 5 symbols", classifyingProgressStatus(2, 5))
        assertEquals("Classifying 3 symbols…", classifyingStartStatus(3))
        assertEquals(1.0, progressFraction(0, 0), 0.0)
        assertEquals(0.25, progressFraction(1, 4), 0.0)
    }

    @Test
    fun `line starts map offsets to one-based lines`() {
        val lines = LineStarts("ab\ncd\n\nef")
        assertEquals(1, lines.line(0))
        assertEquals(1, lines.line(2))
        assertEquals(2, lines.line(3))
        assertEquals(2, lines.line(5))
        assertEquals(3, lines.line(6))
        assertEquals(4, lines.line(7))
        assertEquals(4, lines.line(9))
        assertEquals(1, LineStarts("").line(0))
    }
}

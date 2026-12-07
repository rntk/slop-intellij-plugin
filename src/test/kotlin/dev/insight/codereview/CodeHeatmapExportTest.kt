package dev.insight.codereview

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeHeatmapExportTest {
    private val retry = HeatBlock("src/Retry.kt", "/repo/src/Retry.kt", "retry", null, 10..14, "fun retry() {\n  // ```\n}")
    private val log = HeatBlock("src/Log.kt", "/repo/src/Log.kt", "log", null, 3..3, "log()")
    private val other = HeatBlock("src/Other.kt", "/repo/src/Other.kt", "other", null, 1..5, "x")
    private val files =
        listOf(
            HeatFile("src/Log.kt", "/repo/src/Log.kt", "", listOf(log)),
            HeatFile("src/Retry.kt", "/repo/src/Retry.kt", "", listOf(retry)),
            HeatFile("src/Other.kt", "/repo/src/Other.kt", "", listOf(other)),
        )
    private val scores = mapOf(retry.id to 0.9, log.id to 0.6, other.id to 0.1)
    private val context = HeatExportContext("Where are retries handled?", 50, 3, "src")

    private fun entries() = heatExportEntries(files, scores, 0.5)

    @Test fun `entries keep only blocks at or above the threshold, best first`() {
        assertEquals(listOf(retry, log), entries().map { it.block })
    }

    @Test fun `paths and lines lists one reference per block`() {
        assertEquals(
            "src/Retry.kt:10-14\nsrc/Log.kt:3",
            formatHeatmapExport(entries(), HeatmapExportFormat.PATHS_AND_LINES, context),
        )
    }

    @Test fun `markdown states the query and fences code longer than any backtick run in it`() {
        val text = formatHeatmapExport(entries(), HeatmapExportFormat.MARKDOWN, context)
        assertTrue(text.contains("- Query: \"Where are retries handled?\""))
        assertTrue(text.contains("## 1. `src/Retry.kt:10-14` — 90%"))
        assertTrue(text.contains("````kt\nfun retry() {"))
        assertTrue(text.contains("## 2. `src/Log.kt:3` — 60%"))
    }

    @Test fun `json carries query, threshold, and each match with code`() {
        val root = JsonParser.parseString(formatHeatmapExport(entries(), HeatmapExportFormat.JSON, context)).asJsonObject
        assertEquals("Where are retries handled?", root["query"].asString)
        assertEquals(50, root["thresholdPercent"].asInt)
        assertEquals(3, root["totalBlocks"].asInt)
        val first = root["matches"].asJsonArray[0].asJsonObject
        assertEquals("src/Retry.kt:10-14", first["location"].asString)
        assertEquals(0.9, first["score"].asDouble, 1e-9)
        assertEquals(retry.code, first["code"].asString)
    }
}

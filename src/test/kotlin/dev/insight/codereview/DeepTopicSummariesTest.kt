package dev.insight.codereview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmRole
import dev.insight.review.OutlineDeclaration
import dev.insight.review.RadarSymbolKind
import dev.insight.review.RadarSymbols
import dev.insight.review.ReviewTopics
import dev.insight.review.SourceOutline
import dev.insight.review.Summary
import dev.insight.review.SummaryKind
import dev.insight.review.reviewJson
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepTopicSummariesTest {
    private val text = (1..12).joinToString("\n") { if (it in setOf(4, 8, 12)) "" else "line $it" } + "\n"

    private fun decl(
        name: String,
        lines: IntRange,
    ) = OutlineDeclaration(RadarSymbolKind.FUNCTION, name, lines, bytes = 10, symbols = RadarSymbols(mapOf(RadarSymbolKind.FUNCTION to 1)))

    private val units =
        extractDeepTopicUnitsFromOutline(
            "src/Store.kt",
            "/p/src/Store.kt",
            text,
            SourceOutline(listOf(decl("load", 1..3), decl("save", 5..7), decl("render", 9..11))),
        )
    private val load = units[0]
    private val save = units[1]
    private val render = units[2]

    private fun topics() =
        ReviewTopics(units)
            .assign(load.path, "Storage>Reading")
            .assign(save.path, "Storage>Writing")
            .assign(render.path, "Presentation>Views")

    @Test
    fun `symbols reuse their reasons and topics are written bottom up up to the root`() =
        runBlockingWithTimeout {
            val topics = topics()
            val reasons = deepTopicReasons(units, mapOf(load.path to "Loads the store.", save.path to "Saves the store."))
            var saved = deepTopicSummaryStart(deepTopicSummariesFor(topics, null), reasons)
            val model = TopicSummaryModel()

            val run =
                summarizeDeepTopics(model::complete, saved, DeepTopicSummaryEvidence("src"), save = { entries ->
                    saved.summarize(entries).also { saved = it }
                })

            assertNull(run.error)
            assertTrue(run.summaries.complete)
            val tree = run.summaries.tree
            val leaf = { unit: DeepTopicSource -> tree.nodes.single { it.kind == SummaryKind.FILE && it.path == unit.path } }
            assertEquals("Loads the store.", run.summaries.text(leaf(load).id))
            assertEquals("Saves the store.", run.summaries.text(leaf(save).id))
            // Only the symbol without a reason is read; it shows as a symbol with its own numbered lines.
            val leafItems = model.requests.flatMap(model::nodes).filter { it.has("code") }
            assertEquals(listOf("render"), leafItems.map { it["symbol"].asString })
            assertEquals("9|line 9\n10|line 10\n11|line 11", leafItems.single()["code"].asString)
            val storage = tree.nodes.single { it.kind == SummaryKind.DIRECTORY && it.label == "Storage" }
            assertNotNull(run.summaries.text(storage.id))
            assertNotNull(run.summaries.text(tree.root.id))
        }

    @Test
    fun `import blocks get a placeholder and are never sent to the model`() =
        runBlockingWithTimeout {
            val import =
                DeepTopicSource(
                    path = "src/Store.kt#imports",
                    filePath = "src/Store.kt",
                    absolutePath = "/p/src/Store.kt",
                    qualifiedName = "imports",
                    symbolKind = null,
                    lines = 1..1,
                    fileText = text,
                    text = "import a.B\n",
                    symbolCounts = null,
                    fingerprint = "imports",
                    imports = listOf(DeepTopicImport("a.B", 1..1)),
                )
            val topics =
                ReviewTopics(units + import)
                    .assign(load.path, "Storage>Reading")
                    .assign(save.path, "Storage>Writing")
                    .assign(render.path, "Presentation>Views")
                    .assign(import.path, "Storage>Imports")
            val reasons = deepTopicReasons(units, units.associate { it.path to "Does ${it.qualifiedName}." })
            var saved = deepTopicSummaryStart(deepTopicSummariesFor(topics, null), reasons)
            val model = TopicSummaryModel()

            val run =
                summarizeDeepTopics(model::complete, saved, DeepTopicSummaryEvidence("src"), save = { entries ->
                    saved.summarize(entries).also { saved = it }
                })

            assertNull(run.error)
            val leaf =
                run.summaries.tree.nodes
                    .single { it.kind == SummaryKind.FILE && it.path == import.path }
            assertEquals(IMPORTS_PLACEHOLDER, run.summaries.text(leaf.id))
            assertTrue(model.requests.flatMap(model::nodes).none { it["symbol"]?.asString == "imports" })
        }

    @Test
    fun `a changed topic drops only its own summary and those above it`() {
        val first = deepTopicSummariesFor(topics(), null)
        val tree = first.tree

        fun leaf(unit: DeepTopicSource) = tree.nodes.single { it.kind == SummaryKind.FILE && it.path == unit.path }.id
        val storage = tree.nodes.single { it.label == "Storage" }.id
        // Topics with a single child take that child's summary; Storage and the root are written from two children.
        val withTopics =
            first
                .summarize(
                    mapOf(
                        leaf(load) to Summary.plain("Loads."),
                        leaf(save) to Summary.plain("Saves."),
                        leaf(render) to Summary.plain("Renders."),
                    ),
                ).summarize(mapOf(storage to Summary.plain("Storage.")))
                .let { it.summarize(mapOf(tree.root.id to Summary.plain("All."))) }
        assertTrue(withTopics.complete)

        assertSame(withTopics, deepTopicSummariesFor(topics(), withTopics))

        val moved = deepTopicSummariesFor(topics().assign(render.path, "Presentation>Views>Pages"), withTopics)
        val movedStorage = moved.tree.nodes.single { it.label == "Storage" }
        assertEquals("Storage.", moved.text(movedStorage.id))
        assertNull(moved.text(moved.tree.root.id))
    }

    @Test
    fun `unknown gap units summarize with unknown gap symbol_kind and exact lines`() =
        runBlockingWithTimeout {
            val gapText = "val config = 1\nfun load() {\n    read()\n}\n"
            val outline = SourceOutline(listOf(decl("load", 2..4)))
            val gapUnits = extractDeepTopicUnitsFromOutline("src/Cfg.kt", "/p/src/Cfg.kt", gapText, outline)
            val gap = gapUnits.single { it.isGap }
            val loadUnit = gapUnits.single { !it.isGap }
            val topics =
                ReviewTopics(gapUnits)
                    .assign(gap.path, "Configuration > Constants")
                    .assign(loadUnit.path, "Configuration > Loading")
            val reasons = deepTopicReasons(gapUnits, mapOf(loadUnit.path to "Loads config."))
            var saved = deepTopicSummaryStart(deepTopicSummariesFor(topics, null), reasons)
            val model = TopicSummaryModel()

            val run =
                summarizeDeepTopics(model::complete, saved, DeepTopicSummaryEvidence("src"), save = { entries ->
                    saved.summarize(entries).also { saved = it }
                })

            assertNull(run.error)
            assertTrue(run.summaries.complete)
            val leafItems = model.requests.flatMap(model::nodes).filter { it.has("code") }
            val item = leafItems.single()
            assertEquals(UNKNOWN_GAP_UNIT, item["symbol_kind"].asString)
            assertEquals("Cfg.kt (unknown gap)", item["symbol"].asString)
            assertEquals(1, item["start_line"].asInt)
            assertEquals(1, item["end_line"].asInt)
            assertEquals("1|val config = 1", item["code"].asString)
        }
}

/** Answers every node with its id; symbols cite their first line and topics every claim of their children. */
private class TopicSummaryModel {
    val requests = mutableListOf<CompletionRequest>()

    fun nodes(request: CompletionRequest): List<JsonObject> =
        JsonParser
            .parseString(request.messages.last { it.role == LlmRole.USER }.content)
            .asJsonObject["nodes"]
            .asJsonArray
            .map { it.asJsonObject }

    fun complete(request: CompletionRequest): Completion {
        synchronized(requests) { requests += request }
        val summaries =
            nodes(request).map { node ->
                val segment = mutableMapOf<String, Any>("text" to "Summary of ${node["id"].asInt}.")
                node["start_line"]?.let { segment["from"] = listOf(it.asString) }
                node["children"]?.asJsonArray?.let { children ->
                    val claims = children.flatMap { child -> child.asJsonObject["claims"].asJsonArray }
                    segment["from"] = claims.map { it.asJsonObject["cite"].asString }
                }
                mapOf("id" to node["id"].asInt, "segments" to listOf(segment))
            }
        return Completion(reviewJson.toJson(mapOf("summaries" to summaries)))
    }
}

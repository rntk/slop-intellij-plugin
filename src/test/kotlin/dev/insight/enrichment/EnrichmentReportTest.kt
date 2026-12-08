package dev.insight.enrichment

import com.google.gson.JsonParser
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnrichmentReportTest {
    private val nodes = (0..3).map { EnricherFakes.node(it, "f$it") }
    private val facts = (0..2).associateWith { EnricherFakes.facts(it, "f$it") }
    private val input = EnrichmentInput("demo", CallGraph(nodes, emptySet(), false), facts)

    private fun enrichment(
        nodes: Map<Int, NodeAnnotation> = emptyMap(),
        heuristics: Map<Int, Heuristics> = emptyMap(),
        edges: Map<CallGraphEdge, EdgeAnnotation> = emptyMap(),
        flows: List<Flow> = emptyList(),
        groupLabels: Map<String, GroupLabel> = emptyMap(),
        summaries: Map<Int, FunctionSummary> = emptyMap(),
        effects: Map<Int, Effects> = emptyMap(),
        metrics: Map<Int, StructuralMetrics> = emptyMap(),
        visibility: Map<Int, Double> = emptyMap(),
    ) = Enrichment(
        nodes,
        heuristics,
        metrics,
        edges,
        listOf(Domain("billing", "Billing", "Charges")),
        flows,
        groupLabels,
        visibility,
        EnrichmentStats(llmRequests = 2),
        summaries,
        effects,
    )

    private fun report(
        enrichment: Enrichment,
        floor: Double = 0.5,
    ) = JsonParser.parseString(EnrichmentReport.toJson(input, enrichment, floor)).asJsonObject

    @Test fun `empty enrichment lists only stats domains labels and flows`() {
        val json = report(enrichment())
        assertEquals(2, json["stats"].asJsonObject["llmRequests"].asInt)
        assertEquals("billing", json["domains"].asJsonArray[0].asJsonObject["id"].asString)
        assertEquals(0, json["groupLabels"].asJsonObject.size())
        assertEquals(0, json["flows"].asJsonArray.size())
        assertEquals(0, json["symbols"].asJsonArray.size())
    }

    @Test fun `group labels are sorted and summary is optional`() {
        val json =
            report(
                enrichment(groupLabels = mapOf("b" to GroupLabel("b", "B", "about b"), "a" to GroupLabel("a", "A", null))),
            )
        val labels = json["groupLabels"].asJsonObject
        assertEquals(listOf("a", "b"), labels.keySet().toList())
        assertFalse(labels["a"].asJsonObject.has("summary"))
        assertEquals("about b", labels["b"].asJsonObject["summary"].asString)
    }

    @Test fun `flows name nodes by symbol and fall back to graph name or id`() {
        val flow = Flow("f", "Flow", null, 0, listOf(0, 3, 9), emptySet())
        val flowJson = report(enrichment(flows = listOf(flow)))["flows"].asJsonArray.single().asJsonObject
        assertEquals("Foo.f0", flowJson["entry"].asString)
        assertFalse(flowJson.has("description"))
        assertEquals(listOf("Foo.f0", "f3", "#9"), flowJson["nodes"].asJsonArray.map { it.asString })
        val described = report(enrichment(flows = listOf(flow.copy(description = "d"))))["flows"].asJsonArray.single().asJsonObject
        assertEquals("d", described["description"].asString)
    }

    @Test fun `symbols without any judgment are omitted`() {
        val json = report(enrichment(nodes = mapOf(1 to NodeAnnotation())))
        assertEquals(listOf("src/Foo.kt:Foo.f1"), json["symbols"].asJsonArray.map { it.asJsonObject["key"].asString })
    }

    @Test fun `annotation fields are rounded and concerns respect the floor`() {
        val annotation =
            NodeAnnotation(
                concerns = mapOf("low" to 0.2, "mid" to 0.555, "high" to 0.9),
                phase = ChoiceValue("run", emptyMap(), 0.876),
                layer = ChoiceValue("core", emptyMap(), 0.5),
                domain = ChoiceValue("billing", emptyMap(), 0.1234),
                importance = ScoreValue(3.0, 4, 0.5),
                entryPoint = 0.333,
                utility = 0.999,
            )
        val symbol = report(enrichment(nodes = mapOf(0 to annotation)))["symbols"].asJsonArray.single().asJsonObject
        val concerns = symbol["concerns"].asJsonObject
        assertEquals(listOf("high", "mid"), concerns.keySet().toList())
        assertEquals(0.56, concerns["mid"].asDouble, 0.0)
        assertEquals("run (0.88)", symbol["phase"].asString)
        assertEquals("core (0.5)", symbol["layer"].asString)
        assertEquals("billing (0.12)", symbol["domain"].asString)
        assertEquals(3.0, symbol["importance"].asDouble, 0.0)
        assertEquals(0.33, symbol["entryPoint"].asDouble, 0.0)
        assertEquals(1.0, symbol["utility"].asDouble, 0.0)
        assertEquals("function", symbol["kind"].asString)
        assertEquals("Foo.f0", symbol["name"].asString)
        val lenient = report(enrichment(nodes = mapOf(0 to annotation)), floor = 0.0)["symbols"].asJsonArray.single().asJsonObject
        assertEquals(3, lenient["concerns"].asJsonObject.size())
    }

    @Test fun `summary effects metrics visibility rules and calls are included`() {
        val enrichment =
            enrichment(
                heuristics = mapOf(0 to Heuristics(setOf("test", "entry:main"))),
                summaries = mapOf(0 to FunctionSummary("Does it", "long", FunctionRole.CORE, true)),
                effects = mapOf(0 to Effects(setOf("storage"), setOf("network", "storage"))),
                metrics = mapOf(0 to StructuralMetrics(2, 3, 0.1, false)),
                visibility = mapOf(0 to 0.456),
                edges =
                    mapOf(
                        CallGraphEdge(0, 2) to EdgeAnnotation(0.1, 0.9),
                        CallGraphEdge(0, 1) to EdgeAnnotation(0.25, 0.75),
                        CallGraphEdge(1, 2) to EdgeAnnotation(0.0, 0.0),
                    ),
            )
        val symbol = report(enrichment)["symbols"].asJsonArray.single().asJsonObject
        assertFalse(symbol.has("concerns"))
        assertEquals("Does it", symbol["summary"].asJsonObject["label"].asString)
        val effects = symbol["effects"].asJsonObject
        assertEquals(listOf("storage"), effects["own"].asJsonArray.map { it.asString })
        assertEquals(listOf("network", "storage"), effects["reached"].asJsonArray.map { it.asString })
        assertEquals(0.46, symbol["visibility"].asDouble, 0.0)
        assertEquals(2, symbol["fanIn"].asInt)
        assertEquals(3, symbol["fanOut"].asInt)
        assertEquals(listOf("entry:main", "test"), symbol["rules"].asJsonArray.map { it.asString })
        val calls = symbol["calls"].asJsonObject
        assertEquals(listOf("Foo.f1", "Foo.f2"), calls.keySet().toList())
        assertEquals("continues=0.75 error=0.25", calls["Foo.f1"].asString)
    }

    @Test fun `symbols are ordered by key and bare symbols have no optional sections`() {
        val enrichment = enrichment(heuristics = mapOf(2 to Heuristics(setOf("t")), 0 to Heuristics(setOf("t"))))
        val symbols = report(enrichment)["symbols"].asJsonArray.map { it.asJsonObject }
        assertEquals(listOf("Foo.f0", "Foo.f2"), symbols.map { it["name"].asString })
        val first = symbols.first()
        assertNull(first["calls"])
        assertNull(first["effects"])
        assertTrue(first.has("rules"))
    }
}

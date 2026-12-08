package dev.insight.enrichment

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * Human-readable JSON of an [Enrichment], keyed by symbol rather than graph id, for inspection and for
 * experimenting with visualizations outside the IDE. Probabilities are rounded; concerns below `concernFloor` are left out.
 */
object EnrichmentReport {
    fun toJson(
        input: EnrichmentInput,
        enrichment: Enrichment,
        concernFloor: Double = 0.5,
    ): String {
        val name = { id: Int -> symbolName(input, id) }
        val root = JsonObject()
        root.add("stats", gson.toJsonTree(enrichment.stats))
        root.add("domains", JsonArray().apply { enrichment.domains.forEach { add(gson.toJsonTree(it)) } })
        root.add("groupLabels", groupLabelsJson(enrichment))
        root.add("flows", JsonArray().apply { enrichment.flows.forEach { add(flowJson(it, name)) } })
        root.add(
            "symbols",
            JsonArray().apply {
                input.facts.values.sortedBy { it.key }.forEach { facts ->
                    val id = facts.id
                    val tags = enrichment.heuristics[id]?.tags.orEmpty()
                    if (enrichment.nodes[id] == null && tags.isEmpty() && id !in enrichment.summaries) return@forEach
                    add(symbolJson(facts, enrichment, concernFloor, name))
                }
            },
        )
        return gson.toJson(root)
    }

    private fun symbolName(
        input: EnrichmentInput,
        id: Int,
    ) = input.facts[id]?.let { listOf(it.container, it.name).filter(String::isNotBlank).joinToString(".") }
        ?: input.graph.nodes
            .getOrNull(id)
            ?.name ?: "#$id"

    private fun groupLabelsJson(enrichment: Enrichment) =
        JsonObject().apply {
            enrichment.groupLabels.toSortedMap().forEach { (path, label) ->
                add(
                    path,
                    JsonObject().apply {
                        addProperty("label", label.label)
                        label.summary?.let { addProperty("summary", it) }
                    },
                )
            }
        }

    private fun flowJson(
        flow: Flow,
        name: (Int) -> String,
    ) = JsonObject().apply {
        addProperty("id", flow.id)
        addProperty("name", flow.name)
        flow.description?.let { addProperty("description", it) }
        addProperty("entry", name(flow.entry))
        add("nodes", JsonArray().apply { flow.nodes.forEach { add(name(it)) } })
    }

    private fun symbolJson(
        facts: SymbolFacts,
        enrichment: Enrichment,
        concernFloor: Double,
        name: (Int) -> String,
    ): JsonObject {
        val id = facts.id
        val tags = enrichment.heuristics[id]?.tags.orEmpty()
        return JsonObject().apply {
            addProperty("key", facts.key)
            addProperty("name", name(id))
            addProperty("kind", facts.kind.name.lowercase())
            enrichment.nodes[id]?.let { addAnnotation(it, concernFloor) }
            enrichment.summaries[id]?.let { add("summary", FunctionSummarizer.encode(it)) }
            enrichment.effects[id]?.let { e ->
                add(
                    "effects",
                    JsonObject().apply {
                        add("own", JsonArray().apply { e.own.sorted().forEach(::add) })
                        add("reached", JsonArray().apply { e.reached.sorted().forEach(::add) })
                    },
                )
            }
            enrichment.visibility[id]?.let { addProperty("visibility", it.round()) }
            enrichment.metrics[id]?.let {
                addProperty("fanIn", it.fanIn)
                addProperty("fanOut", it.fanOut)
            }
            if (tags.isNotEmpty()) add("rules", JsonArray().apply { tags.sorted().forEach(::add) })
            val calls = enrichment.edges.filterKeys { it.caller == id }
            if (calls.isNotEmpty()) {
                add(
                    "calls",
                    JsonObject().apply {
                        calls.entries.sortedBy { name(it.key.callee) }.forEach { (edge, e) ->
                            addProperty(
                                name(edge.callee),
                                "continues=${e.continuesOperation.round()} error=${e.errorPath.round()}",
                            )
                        }
                    },
                )
            }
        }
    }

    private fun JsonObject.addAnnotation(
        a: NodeAnnotation,
        concernFloor: Double,
    ) {
        add(
            "concerns",
            JsonObject().apply {
                a.concerns
                    .filterValues { it >= concernFloor }
                    .entries
                    .sortedByDescending { it.value }
                    .forEach { (concern, p) -> addProperty(concern, p.round()) }
            },
        )
        a.phase?.let { addProperty("phase", "${it.choice} (${it.confidence.round()})") }
        a.layer?.let { addProperty("layer", "${it.choice} (${it.confidence.round()})") }
        a.domain?.let { addProperty("domain", "${it.choice} (${it.confidence.round()})") }
        a.importance?.let { addProperty("importance", it.score.round()) }
        a.entryPoint?.let { addProperty("entryPoint", it.round()) }
        a.utility?.let { addProperty("utility", it.round()) }
    }

    private fun Double.round() = Math.round(this * 100) / 100.0

    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
}
